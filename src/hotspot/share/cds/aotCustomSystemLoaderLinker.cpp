/*
 * Copyright (c) 2026, JetBrains s.r.o. All rights reserved.
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This code is free software; you can redistribute it and/or modify it
 * under the terms of the GNU General Public License version 2 only, as
 * published by the Free Software Foundation.
 *
 * This code is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or
 * FITNESS FOR A PARTICULAR PURPOSE.  See the GNU General Public License
 * version 2 for more details (a copy is included in the LICENSE file that
 * accompanied this code).
 *
 * You should have received a copy of the GNU General Public License version
 * 2 along with this work; if not, write to the Free Software Foundation,
 * Inc., 51 Franklin St, Fifth Floor, Boston, MA 02110-1301 USA.
 *
 */

#include "cds/aotClassLinker.hpp"
#include "cds/aotCustomSystemLoaderLinker.hpp"
#include "cds/aotLinkedClassBulkLoader.hpp"
#include "cds/aotLinkedClassTable.hpp"
#include "cds/aotLogging.hpp"
#include "cds/archiveBuilder.hpp"
#include "cds/archiveUtils.inline.hpp"
#include "cds/cds_globals.hpp"
#include "cds/cdsConfig.hpp"
#include "cds/cdsProtectionDomain.hpp"
#include "cds/runTimeClassInfo.hpp"
#include "classfile/classFileStream.hpp"
#include "classfile/classLoader.hpp"
#include "classfile/classLoaderData.inline.hpp"
#include "classfile/dictionary.hpp"
#include "classfile/javaClasses.inline.hpp"
#include "classfile/loaderConstraints.hpp"
#include "classfile/moduleEntry.hpp"
#include "classfile/symbolTable.hpp"
#include "classfile/systemDictionary.hpp"
#include "classfile/systemDictionaryShared.hpp"
#include "classfile/vmClasses.hpp"
#include "classfile/vmSymbols.hpp"
#include "logging/log.hpp"
#include "memory/resourceArea.hpp"
#include "memory/universe.hpp"
#include "oops/arrayKlass.hpp"
#include "oops/constantPool.inline.hpp"
#include "oops/cpCache.hpp"
#include "oops/instanceKlass.hpp"
#include "oops/klass.inline.hpp"
#include "oops/objArrayKlass.hpp"
#include "oops/objArrayOop.inline.hpp"
#include "oops/oopHandle.inline.hpp"
#include "oops/resolvedFieldEntry.hpp"
#include "oops/resolvedMethodEntry.hpp"
#include "prims/jvmtiExport.hpp"
#include "runtime/arguments.hpp"
#include "runtime/atomic.hpp"
#include "runtime/fieldDescriptor.inline.hpp"
#include "runtime/handles.inline.hpp"
#include "runtime/java.hpp"
#include "runtime/javaCalls.hpp"
#include "runtime/mutexLocker.hpp"
#include "runtime/os.hpp"
#include "runtime/signature.hpp"
#include "runtime/synchronizer.hpp"
#include "runtime/vmOperations.hpp"
#include "runtime/vmThread.hpp"
#include "utilities/growableArray.hpp"
#include "utilities/ostream.hpp"
#include "utilities/permitForbiddenFunctions.hpp"
#include "utilities/resourceHash.hpp"
#if INCLUDE_JVMTI
#include "prims/jvmtiEnvBase.hpp"
#endif

// The only loader class and profile supported.
static const char* const SUPPORTED_LOADER_CLASS = "com.intellij.util.lang.PathClassLoader";
static const char* const SUPPORTED_PROFILE = "intellij.PathClassLoader/1";

static const int TABLE_SIZE = 15889; // prime number

// Per-class flags stored in the prelinked array.
static const u1 CLASS_PRELINKED = 1;     // linking result kept in the cache
// Flag value 2 marked older caches that could retain member entries without the required loader constraints.
static const u1 CLASS_CP_RESTRICTED = 4; // the current class and member CP policies were applied
using RequestTable = ResourceHashtable<InstanceKlass*, Array<int>*, TABLE_SIZE, AnyObj::C_HEAP, mtClassShared>;
using StateTable = ResourceHashtable<InstanceKlass*, bool, TABLE_SIZE, AnyObj::C_HEAP, mtClassShared>;
using NameTable = ResourceHashtable<Symbol*, InstanceKlass*, TABLE_SIZE, AnyObj::C_HEAP, mtClassShared>;

// Assembly: the classes of the registered loader in training (DEFINED_BY_CUSTOM_SYSTEM_LOADER), including those
// declined before they are requested.
static StateTable* _trained = nullptr;
// Requested classes, mapped to the CP indices that were resolved during training.
static RequestTable* _requests = nullptr;
// Selection results: true == selected for AOT linking.
static StateTable* _states = nullptr;
static NameTable* _candidates_by_name = nullptr;
// Selected classes, super types first.
static GrowableArrayCHeap<InstanceKlass*, mtClassShared>* _sorted_candidates = nullptr;
static InstanceKlass* _loader_klass = nullptr;
// Assembly: per selected class, whether its linking result is kept (aligned with _sorted_candidates),
// and the builtin classes that archived class CP entries refer to.
static GrowableArrayCHeap<u1, mtClassShared>* _prelinked = nullptr;
static GrowableArrayCHeap<InstanceKlass*, mtClassShared>* _initiated = nullptr;
// Replay: published classes, mapped to whether they are prelinked.
static StateTable* _published = nullptr;

// Replay: every name of the set belongs to its archived class from the binding on (the pin), with the
// publication index of that class, and each class has a restore state. Built before the first class is
// restored and read-only afterwards, except the states (AOTCustomSystemLoaderRestore_lock).
using PinTable = ResourceHashtable<Symbol*, int, TABLE_SIZE, AnyObj::C_HEAP, mtClassShared>;
static PinTable* _pinned = nullptr;
static Array<InstanceKlass*>* _set_classes = nullptr;
enum ClassRestoreState : u1 {
  CLASS_ARCHIVED, // not installed
  CLASS_CLAIMED,  // being installed by one thread
  CLASS_READY,    // installed: in the loader's dictionary
  CLASS_WITHDRAWN = 4, // terminal: the name is defined by the ordinary path
};
static volatile u1* _class_states = nullptr;
// Claim owner, guarded by AOTCustomSystemLoaderRestore_lock.
static JavaThread** _class_owner = nullptr;

static OopHandle _protection_domain;
DEBUG_ONLY(static THREAD_LOCAL bool _restoring_on_this_thread = false;) // no loader code runs during a restore
static GrowableArrayCHeap<ClassPathEntry*, mtClassShared>* _class_path = nullptr;

// A loader descriptor. The canonical text is recorded during
// training and compared verbatim at replay. One field per line:
//   profile=<profile>
//   parent=platform
//   transformer=none
//   bypass=<internal package prefix>         (one line per prefix, e.g. com/intellij/util/lang/)
//   entry=<size> <mtime> <path>              (one line per search entry, in search order)
class LoaderDescriptor : public CHeapObj<mtClassShared> {
public:
  char* _text;
  GrowableArrayCHeap<char*, mtClassShared> _entries; // search order
  GrowableArrayCHeap<char*, mtClassShared> _bypass;  // internal-form prefixes

  LoaderDescriptor(const char* text) : _text(os::strdup(text, mtClassShared)) {
    const char* p = _text;
    while (*p != '\0') {
      const char* eol = strchr(p, '\n');
      size_t len = (eol != nullptr) ? (size_t)(eol - p) : strlen(p);
      char* line = NEW_C_HEAP_ARRAY(char, len + 1, mtClassShared);
      strncpy(line, p, len);
      line[len] = '\0';
      if (strncmp(line, "bypass=", 7) == 0) {
        _bypass.append(os::strdup(line + 7, mtClassShared));
      } else if (strncmp(line, "entry=", 6) == 0) {
        // Skip "<size> <mtime> "
        const char* path = strchr(line + 6, ' ');
        path = (path != nullptr) ? strchr(path + 1, ' ') : nullptr;
        if (path != nullptr) {
          _entries.append(os::strdup(path + 1, mtClassShared));
        }
      }
      FREE_C_HEAP_ARRAY(char, line);
      if (eol == nullptr) {
        break;
      }
      p = eol + 1;
    }
  }

  bool matches_bypass(Symbol* class_name) const {
    for (int i = 0; i < _bypass.length(); i++) {
      if (class_name->starts_with(_bypass.at(i))) {
        return true;
      }
    }
    return false;
  }
};

enum RegistrationState {
  NOT_REGISTERED,
  RECORDED,    // training
  PUBLISHING,  // replay: past the point of no return, publish() not finished
  PUBLISHED,   // replay: publish() finished
  DECLINED,
};

// Returned by registerAOTClassLoader (see jdk.internal.misc.CDS).
static const jint AOT_LOADER_NOT_APPLICABLE = 0;
static const jint AOT_LOADER_RECORDED = 1;
static const jint AOT_LOADER_PUBLISHED = 2;
static const jint AOT_LOADER_DECLINED = 3;

// Mutation kinds (see jdk.internal.misc.CDS).
static const jint AOT_LOADER_APPEND = 0;
static const jint AOT_LOADER_RESET = 1;
static const jint AOT_LOADER_SET_TRANSFORMER = 2;

static bool _registration_started = false;
// Set at the deadline right after initPhase3 (check_registration); no registration is accepted later.
static bool _registration_deadline_passed = false;
static RegistrationState _state = NOT_REGISTERED;
static OopHandle _bound_loader;
static volatile bool _registered_in_training = false;
// Training: the registered descriptor. Assembly: the descriptor from the AOT configuration.
// Replay: the descriptor of the registered (and published) loader.
static LoaderDescriptor* _descriptor = nullptr;

static const char* unsupported_configuration() {
  const char* prop = Arguments::get_property("java.system.class.loader");
  if (prop == nullptr) {
    return "java.system.class.loader is not specified";
  }
  if (strcmp(prop, SUPPORTED_LOADER_CLASS) != 0) {
    return "java.system.class.loader is not com.intellij.util.lang.PathClassLoader";
  }
  return nullptr;
}

static oop bound_loader() {
  return _bound_loader.is_empty() ? (oop)nullptr : _bound_loader.resolve();
}

// The identity of the training loader stays valid after record invalidation.
bool AOTCustomSystemLoaderLinker::is_supported_loader(oop loader) {
  return AOTLinkCustomSystemLoaderClasses && Atomic::load_acquire(&_registered_in_training) &&
         loader != nullptr && loader == bound_loader();
}

bool AOTCustomSystemLoaderLinker::is_defined_by_supported_loader(InstanceKlass* ik) {
  assert(CDSConfig::is_dumping_preimage_static_archive(), "only recorded during training");
  return !ik->is_hidden() && ik->defined_by_other_loaders() && is_supported_loader(ik->class_loader());
}

Array<char>* AOTCustomSystemLoaderLinker::archive_recorded_descriptor() {
  assert(CDSConfig::is_dumping_preimage_static_archive(), "sanity");
  if (Atomic::load_acquire(&_state) != RECORDED) {
    return nullptr;
  }
  GrowableArray<char> chars;
  for (const char* c = _descriptor->_text; ; c++) {
    chars.append(*c);
    if (*c == '\0') {
      break;
    }
  }
  return ArchiveUtils::archive_array(&chars);
}

void AOTCustomSystemLoaderLinker::set_recorded_descriptor(Array<char>* descriptor) {
  assert(CDSConfig::is_dumping_final_static_archive(), "sanity");
  if (descriptor != nullptr && AOTLinkCustomSystemLoaderClasses) {
    _descriptor = new LoaderDescriptor(descriptor->data());
  }
}

// A search entry in the encoding of the file APIs (os::stat, the canonical path, the ZIP library: the platform encoding,
// sun.jnu.encoding, as for java.io) from its descriptor form (modified UTF-8, java_lang_String::as_utf8_string: the
// descriptor is recorded and compared in that form). C-heap, or null if it cannot be converted.
static char* platform_path(const char* entry, JavaThread* current) {
  JavaThread* THREAD = current;
  HandleMark hm(THREAD);
  Handle s = java_lang_String::create_from_str(entry, THREAD);
  char* native = HAS_PENDING_EXCEPTION ? nullptr : java_lang_String::as_platform_dependent_str(s, THREAD);
  if (HAS_PENDING_EXCEPTION) {
    CLEAR_PENDING_EXCEPTION; // treated as an entry that cannot be opened
    return nullptr;
  }
  if (native == nullptr) {
    return nullptr;
  }
  char* copy = os::strdup(native, mtClassShared);
  permit_forbidden_function::free(native); // allocated by GetStringPlatformChars
  return copy;
}

// Built without a lock (opening a JAR leaves the VM) and published once; a thread that loses the race closes its own.
static void init_class_path(JavaThread* current) {
  GrowableArrayCHeap<ClassPathEntry*, mtClassShared>* class_path = new GrowableArrayCHeap<ClassPathEntry*, mtClassShared>(16);
  for (int i = 0; i < _descriptor->_entries.length(); i++) {
    // Only regular files are recorded.
    char* path = platform_path(_descriptor->_entries.at(i), current);
    ClassPathZipEntry* entry = path != nullptr ? ClassLoader::create_class_path_zip_entry(path) : nullptr;
    os::free(path);
    if (entry == nullptr) {
      // Keep the order: an entry that cannot be opened must not let a later entry win.
      for (int j = 0; j < class_path->length(); j++) {
        delete class_path->at(j);
      }
      class_path->clear();
      break;
    }
    class_path->append(entry);
  }
  if (Atomic::cmpxchg(&_class_path, (GrowableArrayCHeap<ClassPathEntry*, mtClassShared>*)nullptr, class_path) != nullptr) {
    for (int i = 0; i < class_path->length(); i++) {
      delete class_path->at(i);
    }
    delete class_path;
  }
}

// The first class file of ik's name in the recorded search order if it is the one of the assembly (size and CRC),
// otherwise null and the reason. Resource-allocated: the caller holds a ResourceMark.
static ClassFileStream* recorded_class_stream(InstanceKlass* ik, const char** reason, JavaThread* current) {
  if (Atomic::load_acquire(&_class_path) == nullptr) {
    init_class_path(current);
  }
  RunTimeClassInfo* record = RunTimeClassInfo::get_for(ik);
  int size = record->crc()->_clsfile_size;
  int crc32 = record->crc()->_clsfile_crc32;

  const char* name = ik->name()->as_C_string();
  size_t len = strlen(name) + 7;
  char* file_name = NEW_RESOURCE_ARRAY(char, len);
  os::snprintf_checked(file_name, len, "%s.class", name);
  for (int i = 0; i < _class_path->length(); i++) {
    ClassFileStream* stream = _class_path->at(i)->open_stream(current, file_name);
    if (stream != nullptr) {
      if (stream->length() == size &&
          ClassLoader::crc32(0, (const char*)stream->buffer(), stream->length()) == crc32) {
        return stream;
      }
      *reason = "defined bytes differ from the first class file in the recorded search order";
      return nullptr;
    }
  }
  *reason = "class file not found in the recorded search order";
  return nullptr;
}

// The bytes defined during training must be identical to the first class file found in the
// recorded search order. This rejects classes changed by a BytecodeTransformer and classes
// from other sources.
static const char* check_class_bytes(InstanceKlass* ik, JavaThread* current) {
  ResourceMark rm(current);
  const char* reason = nullptr;
  recorded_class_stream(ik, &reason, current);
  return reason;
}

void AOTCustomSystemLoaderLinker::note_trained_class(InstanceKlass* ik) {
  assert(CDSConfig::is_dumping_final_static_archive(), "sanity");
  if (_trained == nullptr) {
    _trained = new (mtClass) StateTable();
  }
  _trained->put(ik, true);
}

bool AOTCustomSystemLoaderLinker::is_trained_class(InstanceKlass* holder) {
  if (!holder->defined_by_other_loaders()) {
    return false;
  }
  if (CDSConfig::is_dumping_preimage_static_archive()) {
    return is_supported_loader(holder->class_loader());
  }
  if (CDSConfig::is_dumping_final_static_archive()) {
    return _trained != nullptr && _trained->get(holder) != nullptr;
  }
  return false;
}

void AOTCustomSystemLoaderLinker::request(InstanceKlass* ik, Array<int>* cp_indices, TRAPS) {
  assert(CDSConfig::is_dumping_final_static_archive(), "sanity");
  assert(ik->defined_by_other_loaders() && !ik->is_loaded(), "unregistered class from the preimage");
  if (!AOTLinkCustomSystemLoaderClasses || !CDSConfig::is_dumping_aot_linked_classes()) {
    return;
  }

  const char* reason = unsupported_configuration();
  if (reason == nullptr && _descriptor == nullptr) {
    reason = "no loader descriptor was recorded during training";
  }
  if (reason == nullptr) {
    if (ik->is_hidden()) {
      reason = "hidden class";
    } else if (!ik->is_rewritten()) {
      reason = "not linked during training";
    } else if (_descriptor->matches_bypass(ik->name())) {
      reason = "package is not delegated to the parent loader (bypass rule)";
    }
  }
  if (reason == nullptr) {
    reason = check_class_bytes(ik, THREAD);
  }
  if (reason != nullptr) {
    ResourceMark rm(THREAD);
    log_info(aot, link)("custom system loader: cannot AOT-link %s: %s", ik->external_name(), reason);
    return;
  }

  if (_requests == nullptr) {
    _requests = new (mtClass) RequestTable();
  }
  _requests->put_when_absent(ik, cp_indices);
  if (AOTPrelinkCustomSystemLoaderClasses) {
    SystemDictionaryShared::copy_custom_loader_constraints_from_preimage(ik);
  }
}

void AOTCustomSystemLoaderLinker::finish_requests(TRAPS) {
  if (_requests == nullptr) {
    return;
  }
  // Bind the archived classes to the archived loader class, which must be an AOT-linked app class.
  ResourceMark rm(THREAD);
  const char* prop = Arguments::get_property("java.system.class.loader");
  assert(prop != nullptr && strcmp(prop, SUPPORTED_LOADER_CLASS) == 0, "checked by request()");
  TempNewSymbol name = SymbolTable::new_symbol("com/intellij/util/lang/PathClassLoader");
  Handle app_loader(THREAD, SystemDictionary::cds_app_loader());
  _loader_klass = SystemDictionary::find_instance_klass(THREAD, name, app_loader);
  if (_loader_klass == nullptr || !_loader_klass->is_shared()) {
    log_info(aot, link)("custom system loader: %s is not an archived app class; no classes are AOT-linked", prop);
    _loader_klass = nullptr;
  }
}

static bool try_select(InstanceKlass* ik);

static bool is_selectable_super(InstanceKlass* super) {
  if (super->defined_by_other_loaders()) {
    return try_select(super);
  }
  // PathClassLoader delegates to the platform loader, so supertypes from the builtin
  // application loader are not visible to it (except for the delegated packages).
  return (super->defined_by_boot_loader() || super->defined_by_platform_loader()) &&
         AOTClassLinker::is_candidate(super);
}

static bool try_select(InstanceKlass* ik) {
  bool* state = _states->get(ik);
  if (state != nullptr) {
    return *state;
  }

  const char* reason = nullptr;
  if (_requests->get(ik) == nullptr) {
    reason = "not eligible";
  } else if (ik->java_super() != nullptr && !is_selectable_super(ik->java_super())) {
    reason = "super class is not AOT-linked";
  } else {
    Array<InstanceKlass*>* interfaces = ik->local_interfaces();
    for (int i = 0; i < interfaces->length(); i++) {
      if (!is_selectable_super(interfaces->at(i))) {
        reason = "interface is not AOT-linked";
        break;
      }
    }
  }

  _states->put(ik, reason == nullptr);
  ResourceMark rm;
  if (reason != nullptr) {
    log_info(aot, link)("custom system loader: cannot AOT-link %s: %s", ik->external_name(), reason);
    return false;
  }
  _sorted_candidates->append(ik);
  _candidates_by_name->put_when_absent(ik->name(), ik);
  log_info(aot, link)("custom %s %p", ik->external_name(), ik);
  return true;
}

// A name used by a constraint of a selected class, resolved as the registered loader resolves
// it at run time: a selected class of that loader, or (parent first) an AOT-linked boot or
// platform class. Returns null for any other name, which leaves the class to the runtime checks.
static InstanceKlass* closed_lookup(Symbol* name, Thread* current) {
  if (name->char_at(0) == JVM_SIGNATURE_ARRAY) {
    return nullptr;
  }
  InstanceKlass** selected = _candidates_by_name->get(name);
  if (selected != nullptr) {
    return *selected;
  }
  InstanceKlass* k = SystemDictionary::find_instance_klass(current, name, Handle());
  if (k == nullptr) {
    k = SystemDictionary::find_instance_klass(current, name, Handle(current, SystemDictionary::java_platform_loader()));
  }
  if (k != nullptr && (k->defined_by_boot_loader() || k->defined_by_platform_loader()) &&
      AOTClassLinker::is_candidate(k)) {
    return k;
  }
  return nullptr;
}

// The verification and loader constraints recorded during training, with the real loader, can be
// decided now: all names resolve to classes that are published together or AOT-linked earlier, and
// all loaders are the registered loader or its builtin parents. Mirrors
// VerificationType::resolve_and_check_assignability().
static const char* prelink_blocker(InstanceKlass* ik, Thread* current) {
  if (!ik->verified_at_dump_time()) {
    return "not verified during training";
  }
  RunTimeClassInfo* record = RunTimeClassInfo::get_for(ik); // from the preimage
  for (int i = 0; i < record->num_verifier_constraints(); i++) {
    RunTimeClassInfo::RTVerifierConstraint* vc = record->verifier_constraint_at(i);
    InstanceKlass* target = closed_lookup(vc->name(), current);
    if (target == nullptr) {
      return "a verification constraint names a class outside the published set";
    }
    bool ok;
    if (target->is_interface() &&
        (!record->from_field_is_protected(i) || vc->from_name() != vmSymbols::java_lang_Object())) {
      ok = !record->from_is_array(i) ||
           target == vmClasses::Cloneable_klass() || target == vmClasses::Serializable_klass();
    } else if (record->from_is_object(i)) {
      InstanceKlass* from = closed_lookup(vc->from_name(), current);
      if (from == nullptr) {
        return "a verification constraint names a class outside the published set";
      }
      ok = from->is_subclass_of(target);
    } else {
      ok = false;
    }
    if (!ok) {
      return "a verification constraint does not hold";
    }
  }
  for (int i = 0; i < record->num_loader_constraints(); i++) {
    RunTimeClassInfo::RTLoaderConstraint* lc = record->loader_constraint_at(i);
    char types[] = {lc->_loader_type1, lc->_loader_type2};
    for (char type : types) {
      if (type != (char)ClassLoader::BOOT_LOADER && type != (char)ClassLoader::PLATFORM_LOADER &&
          type != AOTCustomSystemLoaderLinker::LOADER_TYPE) {
        return "a loader constraint involves another loader";
      }
    }
  }
  return nullptr;
}

static void select_prelinked() {
  _prelinked = new GrowableArrayCHeap<u1, mtClassShared>(_sorted_candidates->length());
  _initiated = new GrowableArrayCHeap<InstanceKlass*, mtClassShared>(100);
  StateTable initiated_set;
  Thread* current = Thread::current();
  int count = 0;
  for (int i = 0; i < _sorted_candidates->length(); i++) {
    InstanceKlass* ik = _sorted_candidates->at(i);
    const char* reason = AOTPrelinkCustomSystemLoaderClasses ? prelink_blocker(ik, current) : "disabled";
    _prelinked->append(reason == nullptr ? CLASS_PRELINKED : 0);
    ResourceMark rm;
    if (reason == nullptr) {
      count++;
      log_info(aot, link)("custom %s prelinked", ik->external_name());
    } else if (AOTPrelinkCustomSystemLoaderClasses) {
      log_info(aot, link)("custom %s not prelinked: %s", ik->external_name(), reason);
    }
    if (!AOTPrelinkCustomSystemLoaderClasses) {
      continue;
    }
    // Builtin classes that archived class entries refer to become initiated classes of the loader.
    ConstantPool* cp = ik->constants();
    for (int cp_index = 1; cp_index < cp->length(); cp_index++) {
      if (cp->tag_at(cp_index).is_klass()) {
        Klass* k = cp->resolved_klass_at(cp_index);
        if (k != nullptr && k->is_instance_klass()) {
          InstanceKlass* target = InstanceKlass::cast(k);
          if ((target->defined_by_boot_loader() || target->defined_by_platform_loader()) &&
              target->is_public() && !target->is_hidden() && AOTClassLinker::is_candidate(target) &&
              initiated_set.get(target) == nullptr) {
            initiated_set.put(target, true);
            _initiated->append(target);
          }
        }
      }
    }
  }
  log_info(aot, link)("custom system loader: %d of %d class(es) prelinked, %d builtin class(es) initiated",
                      count, _sorted_candidates->length(), _initiated->length());
}

// A class of the set is installed after its supertypes of the set (restore_class), so they and the class
// itself are installed whenever the class is.
static bool is_restored_with(InstanceKlass* holder, InstanceKlass* target) {
  return holder == target || holder->is_subtype_of(target);
}

int AOTCustomSystemLoaderLinker::class_resolution_determinism(InstanceKlass* holder, InstanceKlass* target) {
  if (!is_trained_class(holder)) {
    return -1; // builtin loaders, other custom loaders, a training without the registered loader: upstream
  }
  bool builtin_target = target->defined_by_boot_loader() || target->defined_by_platform_loader();
  if (CDSConfig::is_dumping_preimage_static_archive()) {
    // Training: keep what may be archived for this loader; the assembly decides again.
    if (target->is_hidden()) {
      return 0;
    }
    return (target->class_loader_data() == holder->class_loader_data() || builtin_target) ? 1 : 0;
  }
  if (CDSConfig::is_dumping_final_static_archive()) {
    if (!is_candidate(holder)) {
      // A class of the registered loader that is not linked (declined at any point, or this assembly does not link
      // AOT classes, e.g. without the full module graph or without -XX:+AOTLinkCustomSystemLoaderClasses): only the
      // holder and its supertypes (checked by the caller), as the upstream training keeps for unregistered classes.
      // Other entries were kept by the training only for the set; the holder is not loaded here.
      return 0;
    }
    if (is_candidate(target)) {
      // Installed into the same loader, which finds it in its dictionary first; only when it is installed with the
      // holder or before it (the holder itself or a supertype), so that using the holder never requires installing
      // another class of the set (CLASS_CP_RESTRICTED).
      return is_restored_with(holder, target) ? 1 : 0;
    }
    // With parent-first delegation, the loader resolves the name of a builtin class to it.
    return (AOTPrelinkCustomSystemLoaderClasses && builtin_target && AOTClassLinker::is_candidate(target)) ? 1 : 0;
  }
  return -1;
}

bool AOTCustomSystemLoaderLinker::allows_member_entries(InstanceKlass* holder,
                                                       const ResolvedMethodEntry* entry) {
  if (!AOTLinkCustomSystemLoaderClasses || !AOTPrelinkCustomSystemLoaderClasses) {
    return false;
  }
  // Exclude invokehandle when writing the preimage, before the final
  // set of AOT-linked classes is known.
  if (entry != nullptr && entry->is_resolved(Bytecodes::_invokehandle)) {
    return false;
  }
  if (CDSConfig::is_dumping_preimage_static_archive()) {
    return is_supported_loader(holder->class_loader());
  }
  if (CDSConfig::is_dumping_final_static_archive()) {
    return is_candidate(holder);
  }
  return false;
}

static bool has_reference_in_signature(Symbol* signature, bool is_method) {
  for (SignatureStream ss(signature, is_method); !ss.is_done(); ss.next()) {
    if (ss.is_reference()) {
      return true;
    }
  }
  return false;
}

#ifdef ASSERT
static void verify_system_cp_target(InstanceKlass* holder, InstanceKlass* target) {
  assert(target != nullptr, "a resolved CP entry must have a target");
  assert(holder == target || holder->is_subtype_of(target) ||
         ((target->defined_by_boot_loader() || target->defined_by_platform_loader()) &&
          AOTClassLinker::is_candidate(target)),
         "archived CP entry of %s targets %s", holder->external_name(), target->external_name());
}
#endif

bool AOTCustomSystemLoaderLinker::can_archive_field_entry(ConstantPool* src_cp, ResolvedFieldEntry* entry) {
  InstanceKlass* holder = src_cp->pool_holder();
  if (!is_candidate(holder)) {
    return true;
  }

  if (!is_candidate(entry->field_holder()) &&
      has_reference_in_signature(src_cp->uncached_signature_ref_at(entry->constant_pool_index()), false)) {
    return false;
  }

  assert(!entry->is_resolved(Bytecodes::_getstatic) && !entry->is_resolved(Bytecodes::_putstatic),
         "static field entry archived for the custom system loader");
  DEBUG_ONLY(verify_system_cp_target(holder, entry->field_holder());)
  return true;
}

bool AOTCustomSystemLoaderLinker::can_archive_method_entry(ConstantPool* src_cp, ResolvedMethodEntry* entry) {
  InstanceKlass* holder = src_cp->pool_holder();
  if (!is_candidate(holder)) {
    return true;
  }

  // A cached method entry need not preserve every defining loader checked by LinkResolver.
  int cp_index = entry->constant_pool_index();
  if (has_reference_in_signature(src_cp->uncached_signature_ref_at(cp_index), true)) {
    return false;
  }

#ifdef ASSERT
  assert(!entry->is_resolved(Bytecodes::_invokestatic) && !entry->is_resolved(Bytecodes::_invokehandle),
         "unsupported method entry archived for the custom system loader");
  if (entry->method() != nullptr) {
    verify_system_cp_target(holder, entry->method()->method_holder());
  }
  if (entry->is_resolved(Bytecodes::_invokeinterface)) {
    verify_system_cp_target(holder, entry->interface_klass());
  }
  if (entry->is_resolved(Bytecodes::_invokevirtual) && !entry->is_vfinal()) {
    int klass_index = src_cp->uncached_klass_ref_index_at(cp_index);
    InstanceKlass* target = entry->is_forced_virtual() ? vmClasses::Object_klass()
        : InstanceKlass::cast(src_cp->resolved_klass_at(klass_index));
    verify_system_cp_target(holder, target);
  }
#endif
  return true;
}

void AOTCustomSystemLoaderLinker::select_candidates() {
  assert_at_safepoint();
  if (_requests == nullptr || _loader_klass == nullptr) {
    return;
  }
  if (!AOTClassLinker::is_candidate(_loader_klass)) {
    log_info(aot, link)("custom system loader: the loader class is not AOT-linked; no classes are AOT-linked");
    return;
  }
  _states = new (mtClass) StateTable();
  _candidates_by_name = new (mtClass) NameTable();
  _sorted_candidates = new GrowableArrayCHeap<InstanceKlass*, mtClassShared>(100);

  GrowableArray<Klass*>* klasses = ArchiveBuilder::current()->klasses();
  for (int i = 0; i < klasses->length(); i++) {
    Klass* k = klasses->at(i);
    if (k->is_instance_klass() && _requests->get(InstanceKlass::cast(k)) != nullptr) {
      try_select(InstanceKlass::cast(k));
    }
  }
  select_prelinked();
}

bool AOTCustomSystemLoaderLinker::is_candidate(InstanceKlass* src_ik) {
  if (_states == nullptr) {
    return false;
  }
  bool* state = _states->get(src_ik);
  return state != nullptr && *state;
}

bool AOTCustomSystemLoaderLinker::has_candidates() {
  return _sorted_candidates != nullptr && _sorted_candidates->length() > 0;
}

// Resolve a class entry of a selected class to another selected class. Both classes are
// installed in the same loader before either can be used, and a class defined by a loader
// is always found in that loader's dictionary first. Only entries that were resolved during
// training are used, so access checks have already succeeded.
// On success the resolved klass is written; the caller then updates the tag.
bool AOTCustomSystemLoaderLinker::try_preresolve_klass_entry(ConstantPool* buffered_cp, int cp_index) {
  if (!has_candidates()) {
    return false;
  }
  ConstantPool* src_cp = ArchiveBuilder::current()->get_source_addr(buffered_cp);
  InstanceKlass* holder = src_cp->pool_holder();
  if (!is_candidate(holder)) {
    return false;
  }
  Array<int>** cp_indices = _requests->get(holder);
  bool resolved_in_training = false;
  if (*cp_indices != nullptr) {
    for (int i = 0; i < (*cp_indices)->length(); i++) {
      if ((*cp_indices)->at(i) == cp_index) {
        resolved_in_training = true;
        break;
      }
    }
  }
  if (!resolved_in_training) {
    return false;
  }
  InstanceKlass** target = _candidates_by_name->get(src_cp->klass_name_at(cp_index));
  if (target == nullptr || !is_restored_with(holder, *target)) {
    return false;
  }

  int resolved_klass_index = buffered_cp->klass_slot_at(cp_index).resolved_klass_index();
  ArchiveBuilder::current()->write_pointer_in_buffer(buffered_cp->resolved_klasses()->adr_at(resolved_klass_index),
                                                     (Klass*)*target);
  if (log_is_enabled(Info, aot, resolve)) {
    ResourceMark rm;
    log_info(aot, resolve)("archived klass CP entry [%3d]: %s custom => %s custom",
                           cp_index, holder->name()->as_C_string(), (*target)->name()->as_C_string());
  }
  return true;
}

void AOTCustomSystemLoaderLinker::write_to_archive(AOTLinkedClassTable* table) {
  if (!has_candidates()) {
    return;
  }
  ResourceMark rm;
  GrowableArray<InstanceKlass*> list;
  for (int i = 0; i < _sorted_candidates->length(); i++) {
    list.append(ArchiveBuilder::current()->get_buffered_addr(_sorted_candidates->at(i)));
  }
  GrowableArray<char> descriptor;
  for (const char* c = _descriptor->_text; ; c++) {
    descriptor.append(*c);
    if (*c == '\0') {
      break;
    }
  }
  table->custom_system_loader()->set_classes(ArchiveUtils::archive_array(&list));
  table->custom_system_loader()->set_loader_klass(ArchiveBuilder::current()->get_buffered_addr(_loader_klass));
  table->custom_system_loader()->set_descriptor(ArchiveUtils::archive_array(&descriptor));
  GrowableArray<u1> prelinked;
  // Test-only (-XX:+WhiteBoxAPI): -Djdk.test.aot.clearCPRestrictedMark=all|<binary name> writes the flag byte of all
  // classes, or of one class, without CLASS_CP_RESTRICTED; nothing else in the cache changes.
  const char* clear = WhiteBoxAPI ? Arguments::get_property("jdk.test.aot.clearCPRestrictedMark") : nullptr;
  for (int i = 0; i < _prelinked->length(); i++) {
    u1 flags = _prelinked->at(i) | CLASS_CP_RESTRICTED; // the only CP policy of the set
    if (clear != nullptr) {
      ResourceMark rm;
      const char* name = _sorted_candidates->at(i)->external_name();
      if (strcmp(clear, "all") == 0 || strcmp(clear, name) == 0) {
        flags &= ~CLASS_CP_RESTRICTED;
        log_info(aot, link)("custom %s: CP-restricted mark cleared (test-only injection)", name);
      }
    }
    prelinked.append(flags);
  }
  table->custom_system_loader()->set_prelinked(ArchiveUtils::archive_array(&prelinked));
  if (_initiated->length() > 0) {
    GrowableArray<InstanceKlass*> initiated;
    for (int i = 0; i < _initiated->length(); i++) {
      initiated.append(_initiated->at(i));
    }
    table->custom_system_loader()->set_initiated(ArchiveUtils::archive_array(&initiated));
  }
  log_info(aot, link)("wrote %d class(es) for category custom", list.length());
}

bool AOTCustomSystemLoaderLinker::validate_runtime_configuration(const char* file_type) {
  if (!AOTLinkCustomSystemLoaderClasses) {
    aot_log_error(aot)("%s has AOT-linked classes for the custom system class loader. "
                       "It cannot be used with -XX:-AOTLinkCustomSystemLoaderClasses", file_type);
    return false;
  }
  const char* reason = unsupported_configuration();
  if (reason != nullptr) {
    aot_log_error(aot)("%s has AOT-linked classes for the custom system class loader. "
                       "It cannot be used with an unsupported loader configuration: %s", file_type, reason);
    return false;
  }
  if (CDSConfig::is_dumping_dynamic_archive()) {
    aot_log_error(aot)("%s has AOT-linked classes for the custom system class loader. "
                       "Dynamic archives on top of it are not supported", file_type);
    return false;
  }
  return true;
}

// ---------------------------------------------------------------------------------------------
// Registration

static bool is_replay() {
  return CDSConfig::is_using_aot_linked_classes() &&
         AOTLinkedClassTable::for_static_archive()->has_custom_system_loader_classes();
}

// Build the canonical descriptor text from the loader's arguments, or return a reason why
// the descriptor is not supported by v1.
static const char* encode_descriptor(Handle loader, const char* profile, objArrayHandle search_order,
                                     Handle parent, objArrayHandle bypass, bool has_transformer,
                                     stringStream* text, JavaThread* current) {
  if (profile == nullptr || strcmp(profile, SUPPORTED_PROFILE) != 0) {
    return "unsupported loader profile";
  }
  // The VM caches the platform loader only after initPhase3; check its class instead.
  if (parent.is_null() || !SystemDictionary::is_platform_class_loader(parent())) {
    return "the parent loader is not the platform loader";
  }
  if (has_transformer) {
    return "a bytecode transformer is installed";
  }
  text->print("profile=%s\nparent=platform\ntransformer=none\n", profile);
  for (int i = 0; i < bypass->length(); i++) {
    oop prefix = bypass->obj_at(i);
    if (prefix == nullptr) {
      return "null bypass prefix";
    }
    char* p = java_lang_String::as_utf8_string(prefix);
    size_t length = strlen(p);
    if (length == 0 || p[length - 1] == '.' || p[length - 1] == '/' || strchr(p, '\n') != nullptr) {
      return "unsupported bypass prefix";
    }
    for (char* c = p; *c != '\0'; c++) {
      if (*c == '.') {
        *c = '/';
      }
    }
    text->print("bypass=%s/\n", p);
  }
  if (search_order->length() == 0) {
    return "empty search order";
  }
  for (int i = 0; i < search_order->length(); i++) {
    oop entry = search_order->obj_at(i);
    if (entry == nullptr) {
      return "null search entry";
    }
    // The descriptor keeps the name in modified UTF-8; the file is looked up in the platform encoding.
    char* path = java_lang_String::as_utf8_string(entry);
    if (strchr(path, '\n') != nullptr) {
      return "unsupported search entry name";
    }
    char* native = java_lang_String::as_platform_dependent_str(Handle(current, entry), current);
    if (current->has_pending_exception()) {
      current->clear_pending_exception();
      return "a search entry name cannot be converted to the platform encoding";
    }
    struct stat st;
    int stat_result = native != nullptr ? os::stat(native, &st) : -1;
    if (native != nullptr) {
      permit_forbidden_function::free(native); // allocated by GetStringPlatformChars
    }
    if (stat_result != 0) {
      return "a search entry does not exist";
    }
    if ((st.st_mode & S_IFMT) != S_IFREG) {
      return "a search entry is not a regular file (directories are not supported)";
    }
    text->print("entry=" INT64_FORMAT " " INT64_FORMAT " %s\n", (int64_t)st.st_size, (int64_t)st.st_mtime, path);
  }
  return nullptr;
}

// First line that differs between two descriptors, for diagnostics.
static void describe_mismatch(const char* recorded, const char* current, outputStream* st) {
  while (*recorded != '\0' || *current != '\0') {
    const char* r_eol = strchr(recorded, '\n');
    const char* c_eol = strchr(current, '\n');
    size_t r_len = r_eol != nullptr ? (size_t)(r_eol - recorded) : strlen(recorded);
    size_t c_len = c_eol != nullptr ? (size_t)(c_eol - current) : strlen(current);
    if (r_len != c_len || strncmp(recorded, current, r_len) != 0) {
      st->print("recorded '%.*s', current '%.*s'", (int)r_len, recorded, (int)c_len, current);
      return;
    }
    recorded = r_eol != nullptr ? r_eol + 1 : recorded + r_len;
    current = c_eol != nullptr ? c_eol + 1 : current + c_len;
  }
}

// Check everything that can make the publication fail. Runs only VM code: no call into the
// loader and no user callback. The loader must not be exposed to other threads until binding completes.
static bool can_publish(AOTLinkedClassTable* table, InstanceKlass* loader_klass, Handle loader,
                        outputStream* reason, JavaThread* current) {
  Array<InstanceKlass*>* classes = table->custom_system_loader()->classes();
  Array<InstanceKlass*>* initiated = table->custom_system_loader()->initiated();
  for (int i = 0; initiated != nullptr && i < initiated->length(); i++) {
    InstanceKlass* k = initiated->at(i);
    InstanceKlass* found = SystemDictionary::find_instance_klass(current, k->name(), loader);
    if (!k->is_loaded() || (found != nullptr && found != k)) {
      reason->print("the builtin class %s referenced by the cache is not available", k->external_name());
      return false;
    }
  }
  if (loader()->klass() != loader_klass) {
    reason->print("the loader is not an instance of the archived %s", loader_klass->external_name());
    return false;
  }
#if INCLUDE_JVMCI
  // JVMCI compiler threads run during publication and reach classes in the loaded state and their
  // archived constant pool entries through CompilerToVM (getImplementor, lookupKlassInPool) without
  // the class state checks that C1 and C2 apply. Not analyzed, so not supported.
  if (UseJVMCICompiler) {
    reason->print("a JVMCI compiler is used");
    return false;
  }
#endif
  ResourceHashtable<InstanceKlass*, bool, 1031> in_table;
  for (int i = 0; i < classes->length(); i++) {
    in_table.put(classes->at(i), true);
  }
  for (int i = 0; i < classes->length(); i++) {
    InstanceKlass* ik = classes->at(i);
    if (ik->class_loader_data() != nullptr ||
        SystemDictionary::find_instance_klass(current, ik->name(), loader) != nullptr) {
      reason->print("%s is already loaded", ik->external_name());
      return false;
    }
    for (int j = -1; j < ik->local_interfaces()->length(); j++) {
      InstanceKlass* super = (j < 0) ? ik->java_super() : ik->local_interfaces()->at(j);
      if (super == nullptr || in_table.get(super) != nullptr) {
        continue;
      }
      // Selected at assembly: an AOT-linked boot or platform class. With parent-first delegation
      // to the platform loader, the loader resolves its name to this class.
      if (!super->is_loaded() || !(super->defined_by_boot_loader() || super->defined_by_platform_loader())) {
        reason->print("super type %s of %s is not loaded by the boot or platform loader",
                      super->external_name(), ik->external_name());
        return false;
      }
      InstanceKlass* found = SystemDictionary::find_instance_klass(current, super->name(), loader);
      if (found != nullptr && found != super) {
        reason->print("super type %s of %s resolves to a different class", super->external_name(), ik->external_name());
        return false;
      }
    }
  }
  return true;
}

// UrlClassLoader.consumeClassData passes a null ProtectionDomain, which ClassLoader.preDefineClass
// replaces with the loader's defaultDomain before the class is defined. Use the same object.
static Handle default_domain(Handle loader, TRAPS) {
  TempNewSymbol name = SymbolTable::new_symbol("defaultDomain");
  TempNewSymbol signature = SymbolTable::new_symbol("Ljava/security/ProtectionDomain;");
  fieldDescriptor fd;
  if (!vmClasses::ClassLoader_klass()->find_local_field(name, signature, &fd) || fd.is_static()) {
    return Handle();
  }
  return Handle(THREAD, loader()->obj_field(fd.offset()));
}

// The packages of the set are defined before any of its classes is installed, so a class of the set is
// never visible without its Package. PathClassLoader defines the Package of each class before defining
// the class (UrlClassLoader.definePackageIfNeeded, all attributes null). ClassLoader.definePackage(String,
// Module) with the unnamed module of the loader registers an equivalent Package (null version info, not
// sealed). It is package-private in java.lang, so it is invoked non-virtually and cannot run loader code.
// One call per package; classes in the unnamed package have no Package.
// Test-only (-XX:+WhiteBoxAPI): -Djdk.test.aot.injectBindingFailure=define-packages fails the binding in
// define_packages, after the names are pinned and the first package is defined (the exit path of every binding failure).
static bool injected_binding_failure() {
  const char* value = WhiteBoxAPI ? Arguments::get_property("jdk.test.aot.injectBindingFailure") : nullptr;
  return value != nullptr && strcmp(value, "define-packages") == 0;
}

static void define_packages(Array<InstanceKlass*>* classes, Handle loader, TRAPS) {
  ClassLoaderData* loader_data = java_lang_ClassLoader::loader_data_acquire(loader());
  Handle module(THREAD, loader_data->unnamed_module()->module());
  TempNewSymbol name = SymbolTable::new_symbol("definePackage");
  TempNewSymbol signature = SymbolTable::new_symbol("(Ljava/lang/String;Ljava/lang/Module;)Ljava/lang/Package;");
  ResourceHashtable<Symbol*, bool, 1031, AnyObj::C_HEAP, mtClass> seen; // holds one reference per package name
  int calls = 0;
  for (int i = 0; i < classes->length() && !HAS_PENDING_EXCEPTION; i++) {
    Symbol* package = ClassLoader::package_from_class_name(classes->at(i)->name());
    if (package == nullptr) {
      continue;
    }
    bool created = false;
    seen.put_if_absent(package, true, &created);
    if (!created) {
      package->decrement_refcount();
      continue;
    }
    Handle package_name = java_lang_String::externalize_classname(package, THREAD);
    if (HAS_PENDING_EXCEPTION) {
      break;
    }
    JavaValue result(T_OBJECT);
    JavaCallArguments args(loader);
    args.push_oop(package_name);
    args.push_oop(module);
    JavaCalls::call_special(&result, vmClasses::ClassLoader_klass(), name, signature, &args, THREAD);
    calls++;
    if (calls == 1 && !HAS_PENDING_EXCEPTION && injected_binding_failure()) {
      Array<InstanceKlass*>* pinned = Atomic::load_acquire(&_set_classes);
      aot_log_error(aot)("Injected binding failure in define_packages after the first package: %d name(s) pinned, state %s",
                         pinned != nullptr ? pinned->length() : 0,
                         Atomic::load_acquire(&_state) == PUBLISHING ? "PUBLISHING" : "other");
      Exceptions::_throw_msg(THREAD, __FILE__, __LINE__, vmSymbols::java_lang_InternalError(),
                             "injected binding failure (WhiteBoxAPI)");
      break;
    }
  }
  seen.iterate_all([] (Symbol* package, bool value) { package->decrement_refcount(); });
  log_debug(aot)("Defined the packages of the AOT-linked classes in the custom system class loader (%d call(s))", calls);
}

static void pin_set(Array<InstanceKlass*>* classes, Handle protection_domain) {
  _pinned = new (mtClassShared) PinTable();
  for (int i = 0; i < classes->length(); i++) {
    _pinned->put(classes->at(i)->name(), i);
  }
  _class_states = NEW_C_HEAP_ARRAY(u1, classes->length(), mtClassShared);
  memset((void*)_class_states, CLASS_ARCHIVED, classes->length());
  _class_owner = NEW_C_HEAP_ARRAY(JavaThread*, classes->length(), mtClassShared);
  memset(_class_owner, 0, classes->length() * sizeof(JavaThread*));
  _protection_domain = OopHandle(Universe::vm_global(), protection_domain());
  Atomic::release_store(&_set_classes, classes);
}

// The publication index of a pinned name of the bound loader, or -1.
static int pinned_index(Symbol* name, oop loader) {
  Array<InstanceKlass*>* classes = Atomic::load_acquire(&_set_classes);
  if (classes == nullptr || loader == nullptr || loader != bound_loader()) {
    return -1;
  }
  int* index = _pinned->get(name);
  if (index == nullptr || Atomic::load_acquire(&_class_states[*index]) == CLASS_WITHDRAWN) {
    return -1; // a withdrawn name is defined by the ordinary path
  }
  return *index;
}

// Every class of the set must carry CLASS_CP_RESTRICTED (one flag byte per class): its archived CP entries then name
// only the class, its supertypes and builtin classes, so that installing it never requires another class of the set.
// Checked before the names are pinned; a cache without the marks is declined.
static bool check_cp_marks(AOTLinkedClassTable* table, outputStream* reason) {
  Array<InstanceKlass*>* classes = table->custom_system_loader()->classes();
  Array<u1>* flags = table->custom_system_loader()->prelinked();
  int marks = flags == nullptr ? 0 : flags->length();
  if (marks != classes->length()) {
    reason->print("the cache has CP marks for %d of %d class(es) of the set", marks, classes->length());
    return false;
  }
  int missing = 0;
  InstanceKlass* first = nullptr;
  for (int i = 0; i < marks; i++) {
    if ((flags->at(i) & CLASS_CP_RESTRICTED) == 0 && missing++ == 0) {
      first = classes->at(i);
    }
  }
  if (missing > 0) {
    ResourceMark rm;
    reason->print("%d of %d class(es) of the set are not marked CP-restricted (first: %s)", missing, marks,
                  first->external_name());
    return false;
  }
  return true;
}

// Test-only pause of the first install of one class (lazy installation, -XX:+WhiteBoxAPI only):
// -Djdk.test.aot.restorePause=<binary name>:after-claim|before-define|after-insert (before-define: restored, before
// SystemDictionary::find_or_define_instance_class with its constraint check). The installing thread waits, holding no
// VM lock and not the restore lock, until WhiteBox releases it (control()).
enum RestorePausePoint { PAUSE_NONE, PAUSE_AFTER_CLAIM, PAUSE_BEFORE_DEFINE, PAUSE_AFTER_INSERT };
static Symbol* _pause_class = nullptr;
static RestorePausePoint _pause_point = PAUSE_NONE;
static volatile int _pause_state = 0; // 0: not reached, 1: paused, 2: released
static int _fail_at_claim = 0;
static bool _fail_without_message = false;
static const char* _fail_before_define = nullptr;
static int _fatal_after_install = 0;

static void init_restore_options() {
  if (!WhiteBoxAPI) {
    return;
  }
  const char* claim = Arguments::get_property("jdk.test.aot.injectInstallFailureAtClaim");
  _fail_at_claim = claim == nullptr ? 0 : atoi(claim);
  const char* message = Arguments::get_property("jdk.test.aot.injectInstallFailureMessage");
  _fail_without_message = message != nullptr && strcmp(message, "none") == 0;
  _fail_before_define = Arguments::get_property("jdk.test.aot.injectFailureBeforeDefine");
  const char* fatal = Arguments::get_property("jdk.test.aot.injectPublicationFailureAfter");
  _fatal_after_install = fatal == nullptr ? 0 : atoi(fatal);

  const char* value = Arguments::get_property("jdk.test.aot.restorePause");
  const char* colon = value == nullptr ? nullptr : strchr(value, ':');
  if (colon == nullptr) {
    return;
  }
  _pause_point = strcmp(colon + 1, "after-claim") == 0 ? PAUSE_AFTER_CLAIM :
                 strcmp(colon + 1, "before-define") == 0 ? PAUSE_BEFORE_DEFINE :
                 strcmp(colon + 1, "after-insert") == 0 ? PAUSE_AFTER_INSERT : PAUSE_NONE;
  stringStream name;
  for (const char* c = value; c < colon; c++) {
    name.put(*c == '.' ? '/' : *c);
  }
  _pause_class = SymbolTable::new_permanent_symbol(name.base());
}

static void maybe_pause(Klass* ik, RestorePausePoint point, JavaThread* current) {
  if (_pause_point != point || ik->name() != _pause_class) {
    return;
  }
  MonitorLocker ml(current, AOTCustomSystemLoaderRestore_lock);
  if (_pause_state != 0) {
    return;
  }
  ResourceMark rm(current);
  log_info(aot)("Install of %s paused %s (WhiteBoxAPI)", ik->external_name(),
                point == PAUSE_AFTER_CLAIM ? "after the claim" :
                point == PAUSE_BEFORE_DEFINE ? "before the define" : "after the dictionary insert");
  _pause_state = 1;
  ml.notify_all();
  while (_pause_state != 2) {
    ml.wait();
  }
}

// RedefineClasses only visits classes on CLD lists. After restore has added this class and its arrays,
// repair references missed by earlier redefinitions. Later redefinitions visit them directly.
void AOTCustomSystemLoaderLinker::adjust_for_redefinitions(InstanceKlass* ik) {
#if INCLUDE_JVMTI
  if (!JvmtiExport::has_redefined_a_class()) {
    return;
  }
  bool trace_name_printed = false;
  ResourceMark rm;
  Array<Method*>* methods = ik->methods();
  for (int i = 0; i < methods->length(); i++) {
    if (methods->at(i)->method_data() != nullptr) {
      methods->at(i)->method_data()->clean_weak_method_links();
    }
  }
  if (ik->vtable_length() > 0) {
    ik->vtable().adjust_method_entries(&trace_name_printed);
    ik->adjust_default_methods(&trace_name_printed);
  }
  if (ik->itable_length() > 0) {
    ik->itable().adjust_method_entries(&trace_name_printed);
  }
  if (ik->constants()->cache() != nullptr) {
    ik->constants()->cache()->adjust_method_entries(&trace_name_printed);
  }
  for (ArrayKlass* ak = ik->array_klasses(); ak != nullptr; ak = ak->higher_dimension()) {
    ak->vtable().adjust_method_entries(&trace_name_printed); // names Object's methods
  }
  log_debug(aot, link)("custom %s adjusted for earlier class redefinitions", ik->external_name());
#endif
}

jint AOTCustomSystemLoaderLinker::old_method_entries_for_testing(Symbol* name) {
  Array<InstanceKlass*>* classes = Atomic::load_acquire(&_set_classes);
  int* index = classes == nullptr ? nullptr : _pinned->get(name);
  if (index == nullptr) {
    return -1;
  }
  InstanceKlass* ik = classes->at(*index);
  jint result = 0;
#if INCLUDE_JVMTI
  if (ik->vtable_length() > 0 && !ik->vtable().check_no_old_or_obsolete_entries()) result |= 1;
  if (ik->itable_length() > 0 && !ik->itable().check_no_old_or_obsolete_entries()) result |= 2;
  if (ik->constants()->cache() != nullptr && !ik->constants()->cache()->check_no_old_or_obsolete_entries()) result |= 4;
  for (ArrayKlass* ak = ik->array_klasses(); ak != nullptr; ak = ak->higher_dimension()) {
    if (!ak->vtable().check_no_old_or_obsolete_entries()) result |= 8;
  }
#endif
  return result;
}

// WhiteBox: restore state of the archived class of a pinned name (0 ARCHIVED, 1 CLAIMED, 2 READY, 4 WITHDRAWN) << 8 | the
// init_state of that archived class; -1 if the name is not pinned. Reads the state without installing anything.
jint AOTCustomSystemLoaderLinker::class_state(Symbol* name) {
  Array<InstanceKlass*>* classes = Atomic::load_acquire(&_set_classes);
  int* index = classes == nullptr ? nullptr : _pinned->get(name);
  if (index == nullptr) {
    return -1;
  }
  return (Atomic::load_acquire(&_class_states[*index]) << 8) | (jint)classes->at(*index)->init_state();
}

// WhiteBox (test support), see the header. Reads only: no install.
jint AOTCustomSystemLoaderLinker::class_info_for_testing(Symbol* name, JavaThread* current) {
  Array<InstanceKlass*>* classes = Atomic::load_acquire(&_set_classes);
  int* index = classes == nullptr ? nullptr : _pinned->get(name);
  oop loader = bound_loader();
  if (index == nullptr || loader == nullptr) {
    return -1;
  }
  InstanceKlass* ik = classes->at(*index);
  ClassLoaderData* loader_data = java_lang_ClassLoader::loader_data_acquire(loader);
  jint info = 0;
  if (loader_data->contains_klass(ik)) info |= 1;
  if (ik->is_unshareable_info_restored()) info |= 2;
  if (ik->is_loaded()) info |= 4;
  {
    MutexLocker mu(current, SystemDictionary_lock);
    if (loader_data->dictionary()->find_class(current, name) == ik) info |= 8;
  }
  {
    MutexLocker ml(current, Compile_lock);
    InstanceKlass* super = ik->java_super();
    for (Klass* sub = super == nullptr ? nullptr : super->subklass(); sub != nullptr; sub = sub->next_sibling()) {
      if (sub == ik) {
        info |= 16;
      }
    }
  }
  return info;
}

// WhiteBox: loader-constraint entry for (name, bound loader): 0 none, 1 without a class, 2 with a class (test support).
jint AOTCustomSystemLoaderLinker::constraint_state(Symbol* name) {
  oop loader = bound_loader();
  if (loader == nullptr) {
    return -1;
  }
  ClassLoaderData* loader_data = java_lang_ClassLoader::loader_data_acquire(loader);
  MutexLocker mu(SystemDictionary_lock);
  return LoaderConstraintTable::constraint_state_for_testing(name, loader_data);
}

// WhiteBox: 0 = check whether installation is paused, 1 = resume.
jint AOTCustomSystemLoaderLinker::restore_control(jint op) {
  MonitorLocker ml(AOTCustomSystemLoaderRestore_lock);
  switch (op) {
  case 0: return _pause_state == 1 ? 1 : 0;
  case 1: _pause_state = 2; ml.notify_all(); return 1;
  default: return -1;
  }
}

#ifdef ASSERT
// The archived resolved class entries of an installed class refer only to installed classes of the set (the class and
// its supertypes, installed first) or to builtin classes.
static void verify_cp_targets_installed(InstanceKlass* ik) {
  Array<Klass*>* resolved = ik->constants()->resolved_klasses();
  for (int i = 0; resolved != nullptr && i < resolved->length(); i++) {
    Klass* k = resolved->at(i);
    if (k != nullptr && k->is_objArray_klass()) {
      k = ObjArrayKlass::cast(k)->bottom_klass();
    }
    if (k != nullptr && k->is_instance_klass() && InstanceKlass::cast(k)->defined_by_other_loaders()) {
      int* index = _pinned->get(k->name());
      assert(index != nullptr && _set_classes->at(*index) == k &&
             (k == ik || Atomic::load_acquire(&_class_states[*index]) == CLASS_READY ||
              ik->class_loader_data()->dictionary()->find_class(JavaThread::current(), k->name()) == k),
             "archived CP entry of %s refers to %s, which is not installed", ik->external_name(), k->external_name());
    }
  }
}
#endif

static volatile int _claims = 0;
static volatile int _installs = 0;
static void inject_publication_failure(InstanceKlass* ik, ClassLoaderData* loader_data, int count, TRAPS);

static void claim(int index, InstanceKlass* ik, Handle loader, TRAPS);
static void withdraw(int index, InstanceKlass* ik, const char* reason, bool restored, JavaThread* current);

// The class defined for the name of a withdrawn class, if any (the ordinary path defines it otherwise).
static InstanceKlass* defined_class(InstanceKlass* ik, Handle loader, JavaThread* current) {
  return SystemDictionary::find_instance_klass(current, ik->name(), loader);
}

static bool holds_loading_lock(Symbol* name, Handle loader, TRAPS) {
  Handle java_name = java_lang_String::externalize_classname(name, CHECK_false);
  TempNewSymbol method = SymbolTable::new_symbol("getClassLoadingLock");
  TempNewSymbol signature = SymbolTable::new_symbol("(Ljava/lang/String;)Ljava/lang/Object;");
  JavaValue result(T_OBJECT);
  JavaCalls::call_virtual(&result, loader, vmClasses::ClassLoader_klass(), method, signature, java_name, CHECK_false);
  Handle lock(THREAD, result.get_oop());
  return lock.not_null() && ObjectSynchronizer::current_thread_holds_lock(THREAD, lock);
}

// Only a class that has never been claimed can be withdrawn without an owner or cleanup.
static bool withdraw_unrestored(int index, InstanceKlass* ik, const char* reason, JavaThread* current) {
  guarantee(Atomic::load_acquire(&_set_classes) != nullptr, "AOT-linked classes are withdrawn only from a pinned set");
  MonitorLocker ml(current, AOTCustomSystemLoaderRestore_lock);
  if (_class_states[index] != CLASS_ARCHIVED) {
    return false;
  }
  Atomic::release_store(&_class_states[index], (u1)CLASS_WITHDRAWN);
  ml.notify_all();
  ResourceMark rm(current);
  log_info(aot)("Withdrawn AOT-linked class %s of the custom system class loader: %s", ik->external_name(), reason);
  return true;
}

static void warn_class_file_load_hook_withdrawal() {
  static volatile int warned = 0;
  if (Atomic::cmpxchg(&warned, 0, 1) == 0) {
    log_warning(aot)("Loading classes of the AOT-linked custom system loader set from bytes "
                     "while ClassFileLoadHook is enabled");
  }
}

// Install a class after its archived supertypes. A withdrawn name is defined by the loader.
InstanceKlass* AOTCustomSystemLoaderLinker::restore_class(int index, Handle loader, TRAPS) {
  InstanceKlass* ik = _set_classes->at(index);
  u1 state = Atomic::load_acquire(&_class_states[index]);
  if (state == CLASS_READY) {
    return ik;
  }
  if (state == CLASS_WITHDRAWN) {
    return defined_class(ik, loader, THREAD);
  }
  if (JvmtiExport::should_post_class_file_load_hook() &&
      withdraw_unrestored(index, ik, "ClassFileLoadHook is enabled", THREAD)) {
    warn_class_file_load_hook_withdrawal();
    return nullptr;
  }
  for (int j = -1; j < ik->local_interfaces()->length(); j++) {
    InstanceKlass* super = (j < 0) ? ik->java_super() : ik->local_interfaces()->at(j);
    if (super != nullptr && super->defined_by_other_loaders()) {
      int* super_index = _pinned->get(super->name());
      assert(super_index != nullptr && *super_index < index, "a supertype of the set precedes its subtypes");
      if (Atomic::load_acquire(&_class_states[*super_index]) != CLASS_READY) {
        Klass* resolved = SystemDictionary::resolve_or_fail(super->name(), loader, true, CHECK_NULL);
        if (Atomic::load_acquire(&_class_states[*super_index]) == CLASS_WITHDRAWN) {
          withdraw_unrestored(index, ik, "a supertype was withdrawn", THREAD);
        } else if (resolved != super || defined_class(super, loader, THREAD) != super) {
          ResourceMark rm(THREAD);
          THROW_MSG_NULL(vmSymbols::java_lang_LinkageError(),
                         err_msg("Unable to resolve archived supertype %s of %s",
                                 super->external_name(), ik->external_name()));
        }
      }
    }
  }
  bool recursive = false;
  {
    MonitorLocker ml(THREAD, AOTCustomSystemLoaderRestore_lock);
    while (_class_states[index] != CLASS_ARCHIVED) {
      if (_class_states[index] == CLASS_READY) {
        return ik;
      }
      if (_class_states[index] == CLASS_WITHDRAWN) {
        break;
      }
      if (_class_owner[index] == THREAD) {
        if (defined_class(ik, loader, THREAD) == ik) {
          // ClassLoad runs after dictionary insertion and before READY.
          return ik;
        }
        recursive = true;
        break;
      }
      ml.wait();
    }
    if (!recursive && _class_states[index] != CLASS_WITHDRAWN) {
      _class_states[index] = CLASS_CLAIMED;
      _class_owner[index] = THREAD;
    }
  }
  if (recursive) {
    ResourceMark rm(THREAD);
    THROW_MSG_NULL(vmSymbols::java_lang_LinkageError(),
                   err_msg("recursive request for class %s while this thread installs it", ik->external_name()));
  }
  if (Atomic::load_acquire(&_class_states[index]) == CLASS_WITHDRAWN) {
    return defined_class(ik, loader, THREAD);
  }
  if (JvmtiExport::should_post_class_file_load_hook()) {
    withdraw(index, ik, "ClassFileLoadHook is enabled", false, THREAD);
    warn_class_file_load_hook_withdrawal();
    return nullptr;
  }
  claim(index, ik, loader, THREAD);
  if (HAS_PENDING_EXCEPTION) {
    Handle error(THREAD, PENDING_EXCEPTION);
    CLEAR_PENDING_EXCEPTION;
    withdraw(index, ik, "installation failed at claim", false, THREAD);
    THROW_HANDLE_NULL(error);
  }
  continue_install(index, ik, loader, CHECK_NULL);
  return ik;
}

// Keep the claim protocol in sync with SystemDictionaryShared::acquire_class_for_current_thread.
static bool claim_class_loader_data(InstanceKlass* ik, Handle loader, Thread* current) {
  assert(CDSConfig::is_using_aot_linked_classes(), "sanity");
  assert(ik->defined_by_other_loaders() && !ik->is_hidden(), "sanity");
  ClassLoaderData* loader_data = ClassLoaderData::class_loader_data(loader());
  MutexLocker mu(current, SharedDictionary_lock);
  if (ik->class_loader_data() != nullptr) {
    return false;
  }
  ik->set_class_loader_data(loader_data);
  return true;
}

// The first step of an install, after the restore-state claim: the CLD claim.
static void claim(int index, InstanceKlass* ik, Handle loader, TRAPS) {
  if (!claim_class_loader_data(ik, loader, THREAD)) {
    // the restore state is the only way to an archived class of the set
    aot_log_error(aot)("AOT-linked class of the custom system class loader claimed elsewhere");
    AOTLinkedClassBulkLoader::exit_on_failure("Unexpected failure when loading aot-linked classes.");
  }
  int claim = Atomic::add(&_claims, 1);
  maybe_pause(ik, PAUSE_AFTER_CLAIM, THREAD);
  if (claim == _fail_at_claim) {
    ResourceMark rm(THREAD);
    aot_log_error(aot)("Injected install failure after the claim of %s (claim %d), before it is installed", ik->external_name(), claim);
    if (_fail_without_message) {
      Exceptions::_throw_msg(THREAD, __FILE__, __LINE__, vmSymbols::java_lang_StackOverflowError(), nullptr);
    } else {
      Exceptions::_throw_msg(THREAD, __FILE__, __LINE__, vmSymbols::java_lang_InternalError(),
                             "injected install failure (WhiteBoxAPI)");
    }
    return;
  }
  {
    ResourceMark rm(THREAD);
    log_info(aot, load)("%-5s %s", "custom", ik->external_name());
  }
}

// A failed installation leaves the original exception pending for the requesting thread.
static void withdraw_after_failure(int index, InstanceKlass* ik, TRAPS) {
  assert(HAS_PENDING_EXCEPTION, "an attempt fails with an exception");
  Handle error(THREAD, PENDING_EXCEPTION);
  CLEAR_PENDING_EXCEPTION;
  withdraw(index, ik, "installation failed", true, THREAD);
  THROW_HANDLE(error);
}

InstanceKlass* AOTCustomSystemLoaderLinker::restore_claimed(InstanceKlass* ik, Handle loader,
                                                            Handle protection_domain, TRAPS) {
  assert(CDSConfig::is_using_aot_linked_classes(), "sanity");
  assert(ik->class_loader_data() == ClassLoaderData::class_loader_data(loader()), "claimed");
  HandleMark hm(THREAD);
  Handle lock_object = SystemDictionary::get_loader_lock_or_null(loader);
  ObjectLocker ol(lock_object, THREAD);
  PackageEntry* pkg_entry = CDSProtectionDomain::get_package_entry_from_class(ik, loader);
  return SystemDictionary::restore_custom_set_class(ik, loader, protection_domain, pkg_entry, THREAD);
}

InstanceKlass* AOTCustomSystemLoaderLinker::define_restored(InstanceKlass* ik, Handle loader, TRAPS) {
  assert(ik->is_unshareable_info_restored(), "restored");
  HandleMark hm(THREAD);
  Handle lock_object = SystemDictionary::get_loader_lock_or_null(loader);
  ObjectLocker ol(lock_object, THREAD);
  return SystemDictionary::find_or_define_instance_class(ik->name(), loader, ik, THREAD);
}

void AOTCustomSystemLoaderLinker::continue_install(int index, InstanceKlass* ik, Handle loader, TRAPS) {
  assert(_class_states[index] == CLASS_CLAIMED, "claimed");
  assert(!ik->has_archived_mirror_index(), "no archived mirror for a class of a custom loader");
  assert(!_restoring_on_this_thread, "a restore does not start another restore");
  ClassLoaderData* loader_data = java_lang_ClassLoader::loader_data_acquire(loader());
  Handle protection_domain(THREAD, _protection_domain.resolve());
  DEBUG_ONLY(_restoring_on_this_thread = true;)
  InstanceKlass* restored = restore_claimed(ik, loader, protection_domain, THREAD);
  DEBUG_ONLY(_restoring_on_this_thread = false;)
  if (HAS_PENDING_EXCEPTION) {
    withdraw_after_failure(index, ik, THREAD);
    return;
  }
  if (restored != ik) {
    aot_log_error(aot)("Unable to restore AOT-linked class %s of the custom system class loader", ik->external_name());
    AOTLinkedClassBulkLoader::exit_on_failure("Unexpected failure when loading aot-linked classes.");
  }

  maybe_pause(ik, PAUSE_BEFORE_DEFINE, THREAD);
  if (_fail_before_define != nullptr) {
    ResourceMark rm(THREAD);
    if (strcmp(_fail_before_define, ik->external_name()) == 0) {
      Exceptions::_throw_oop(THREAD, __FILE__, __LINE__, Universe::out_of_memory_error_java_heap());
      withdraw_after_failure(index, ik, THREAD);
      return;
    }
  }
  // ClassLoader.addClass and ClassLoad callbacks can run Java code and trigger another install.
  InstanceKlass* actual = define_restored(ik, loader, THREAD);
  if (HAS_PENDING_EXCEPTION) {
    if (SystemDictionary::find_instance_klass(THREAD, ik->name(), loader) == ik) {
      // A ClassLoad callback can fail after the class is already in the dictionary.
      MonitorLocker ml(THREAD, AOTCustomSystemLoaderRestore_lock);
      Atomic::release_store(&_class_states[index], (u1)CLASS_READY);
      ml.notify_all();
    } else {
      withdraw_after_failure(index, ik, THREAD);
    }
    return;
  }
  if (actual != ik) {
    aot_log_error(aot)("Unable to install AOT-linked class %s in the custom system class loader", ik->external_name());
    AOTLinkedClassBulkLoader::exit_on_failure("Unexpected failure when loading aot-linked classes.");
  }
  DEBUG_ONLY(verify_cp_targets_installed(ik);)
  int installed = Atomic::add(&_installs, 1);
  if (installed == _fatal_after_install) {
    inject_publication_failure(ik, loader_data, installed, THREAD);
    AOTLinkedClassBulkLoader::exit_on_exception(THREAD);
  }
  maybe_pause(ik, PAUSE_AFTER_INSERT, THREAD);
  {
    MonitorLocker ml(THREAD, AOTCustomSystemLoaderRestore_lock);
    Atomic::release_store(&_class_states[index], (u1)CLASS_READY);
    ml.notify_all();
  }
}

// At a safepoint, detach the class and its arrays from the CLD and clear their mirror handles.
// A mirror already in ClassLoader.classes stays orphaned, as after an ordinary failed define.
class VM_AOTWithdrawRestoredClass : public VM_Operation {
  InstanceKlass* _ik;

  static void withdraw(ClassLoaderData* loader_data, Klass* k) {
    if (!loader_data->contains_klass(k)) {
      return;
    }
    if (k->java_mirror() != nullptr) {
      java_lang_Class::set_klass(k->java_mirror(), nullptr);
      loader_data->remove_handle(k->java_mirror_handle());
      k->clear_java_mirror_handle();
    }
    loader_data->remove_class(k);
  }

 public:
  VM_AOTWithdrawRestoredClass(InstanceKlass* ik) : _ik(ik) {}
  VMOp_Type type() const { return VMOp_AOTWithdrawRestoredClass; }
  void doit() {
    ClassLoaderData* loader_data = _ik->class_loader_data();
    ConstantPoolCache* cache = _ik->constants()->cache();
    if (cache != nullptr) {
      cache->clear_resolved_references(loader_data);
    }
    withdraw(loader_data, _ik);
    for (ArrayKlass* ak = _ik->array_klasses(); ak != nullptr; ak = ak->higher_dimension()) {
      withdraw(loader_data, ak);
    }
  }
};

// The archived class is not used for its name from now on (terminal); the claim ends, waiters wake.
static void withdraw(int index, InstanceKlass* ik, const char* reason, bool restored, JavaThread* current) {
  guarantee(Atomic::load_acquire(&_set_classes) != nullptr, "AOT-linked classes are withdrawn only from a pinned set");
  assert(!ik->is_loaded(), "a published class cannot be withdrawn");
  if (restored) {
    VM_AOTWithdrawRestoredClass op(ik);
    VMThread::execute(&op);
  }
  {
    MonitorLocker ml(current, AOTCustomSystemLoaderRestore_lock);
    assert(_class_states[index] == CLASS_CLAIMED && _class_owner[index] == current, "owned claim");
    Atomic::release_store(&_class_states[index], (u1)CLASS_WITHDRAWN);
    ml.notify_all();
  }
  ResourceMark rm(current);
  log_info(aot)("Withdrawn AOT-linked class %s of the custom system class loader: %s%s", ik->external_name(), reason,
                restored ? " (removed from the class loader data)" : "");
}

// Lazy installation: JVM_FindLoadedClass of the bound loader for a pinned name that is not installed yet.
InstanceKlass* AOTCustomSystemLoaderLinker::find_or_restore(Symbol* name, Handle loader, TRAPS) {
  if (Atomic::load_acquire(&_state) != PUBLISHED) {
    return nullptr;
  }
  int index = pinned_index(name, loader());
  if (index < 0) {
    return nullptr;
  }
  bool locked = holds_loading_lock(name, loader, CHECK_NULL);
  if (!locked) {
    return nullptr;
  }
  return restore_class(index, loader, THREAD);
}

void AOTCustomSystemLoaderLinker::before_definition(Symbol* name, Handle loader, TRAPS) {
  int index = pinned_index(name, loader());
  if (index < 0) {
    return;
  }
  u1 state = Atomic::load_acquire(&_class_states[index]);
  if (state == CLASS_READY || state == CLASS_WITHDRAWN) {
    return;
  }
  bool locked = holds_loading_lock(name, loader, CHECK);
  InstanceKlass* ik = _set_classes->at(index);
  if (locked) {
    // A claim of this thread (a definition from inside its own attempt) keeps the install path and its reentry rules.
    if (!withdraw_unrestored(index, ik, "defined from bytes under the class-loading lock of its name", THREAD)) {
      restore_class(index, loader, THREAD);
    }
    return;
  }
  // Without the lock (Lookup.defineClass, JNI DefineClass, ClassLoader.defineClass outside loadClass): nothing is
  // claimed or waited for, since the locks the definer holds are unknown. The ordinary define makes the definition
  // unique, as without the cache.
  for (;;) {
    if (withdraw_unrestored(index, ik, "defined from bytes without the class-loading lock of its name", THREAD)) {
      return;
    }
    state = Atomic::load_acquire(&_class_states[index]);
    if (state == CLASS_READY || state == CLASS_WITHDRAWN) {
      return; // installed or withdrawn meanwhile: the ordinary define decides
    }
    if (state == CLASS_CLAIMED) {
      break;  // being installed by another thread under the lock: that install defines the name
    }
  }
  ResourceMark rm(THREAD);
  ClassLoaderData* loader_data = java_lang_ClassLoader::loader_data_acquire(loader());
  THROW_MSG(vmSymbols::java_lang_LinkageError(),
            err_msg("loader %s attempted duplicate class definition for %s. (the name belongs to an AOT-linked class "
                    "of the custom system class loader)", loader_data->loader_name_and_id(), name->as_klass_external_name()));
}

void AOTCustomSystemLoaderLinker::check_loaded_class(Symbol* name, Handle loader, InstanceKlass* k, TRAPS) {
  int index = pinned_index(name, loader());
  if (index >= 0 && k != _set_classes->at(index)) {
    ResourceMark rm(THREAD);
    THROW_MSG(vmSymbols::java_lang_LinkageError(),
              err_msg("loadClass returned a class that is not the AOT-linked class %s of the custom system class loader",
                      name->as_klass_external_name()));
  }
}

#ifdef ASSERT
bool AOTCustomSystemLoaderLinker::is_restoring() {
  return _restoring_on_this_thread;
}
#endif

// Test-only fatal failure after the class enters the loader's dictionary.
static void inject_publication_failure(InstanceKlass* ik, ClassLoaderData* loader_data, int count, TRAPS) {
  InstanceKlass* found;
  {
    MutexLocker ml(THREAD, SystemDictionary_lock);
    found = loader_data->dictionary()->find_class(THREAD, ik->name());
  }
  bool in_dictionary = (found == ik);
  aot_log_error(aot)("Injected publication failure after %d AOT-linked class(es) of the custom system class loader: "
                     "%s %s the loader's dictionary, state %s", count, ik->external_name(),
                     in_dictionary ? "is in" : "is NOT in",
                     _state == PUBLISHING ? "PUBLISHING" : _state == PUBLISHED ? "PUBLISHED" : "other");
  THROW_MSG(vmSymbols::java_lang_InternalError(), "injected publication failure (WhiteBoxAPI)");
}

static void publish(AOTLinkedClassTable* table, Handle loader, Handle protection_domain, TRAPS) {
  Array<InstanceKlass*>* classes = table->custom_system_loader()->classes();
  pin_set(classes, protection_domain);
  Array<u1>* prelinked = table->custom_system_loader()->prelinked();
  StateTable* published = new (mtClass) StateTable();
  for (int i = 0; i < classes->length(); i++) {
    published->put(classes->at(i), prelinked != nullptr && (prelinked->at(i) & CLASS_PRELINKED) != 0);
  }
  Atomic::release_store(&_published, published);
  ClassLoaderData* loader_data = SystemDictionary::register_loader(loader);
  {
    // External super types, and the builtin classes that archived CP entries refer to, become
    // initiated classes of the loader, as when the loader delegates their names to its parent.
    // Then the super type checks below find them without calling the loader.
    MonitorLocker ml(THREAD, SystemDictionary_lock);
    Array<InstanceKlass*>* initiated = table->custom_system_loader()->initiated();
    for (int i = 0; initiated != nullptr && i < initiated->length(); i++) {
      InstanceKlass* k = initiated->at(i);
      if (loader_data->dictionary()->find_class(THREAD, k->name()) == nullptr) {
        SystemDictionary::add_to_initiating_loader(THREAD, k, loader_data);
      }
    }
    for (int i = 0; i < classes->length(); i++) {
      InstanceKlass* ik = classes->at(i);
      for (int j = -1; j < ik->local_interfaces()->length(); j++) {
        InstanceKlass* super = (j < 0) ? ik->java_super() : ik->local_interfaces()->at(j);
        if (super != nullptr && !super->defined_by_other_loaders() &&
            loader_data->dictionary()->find_class(THREAD, super->name()) == nullptr) {
          SystemDictionary::add_to_initiating_loader(THREAD, super, loader_data);
        }
      }
    }
  }
  define_packages(classes, loader, THREAD);
  if (HAS_PENDING_EXCEPTION) {
    AOTLinkedClassBulkLoader::exit_on_exception(THREAD);
  }
  init_restore_options();
  // Names are pinned during binding. Class lookup installs classes only after binding completes.
  // Linking stays on the first-use path because verification constraints can call the loader.
}

// A call that is not the registration of the system loader: refused without touching the state.
static jint refuse_call(const char* reason) {
  log_info(aot)("Ignored a registration of a custom class loader: %s", reason);
  return AOT_LOADER_DECLINED;
}

static jint decline(const char* reason, bool replay) {
  assert(_state == NOT_REGISTERED, "a recorded or published state is never replaced");
  Atomic::release_store(&_state, DECLINED);
  if (replay) {
    if (RequireSharedSpaces) {
      aot_log_error(aot)("Unable to publish AOT-linked classes for the custom system class loader: %s", reason);
      vm_exit_during_initialization("Unable to use AOT cache.", nullptr);
    }
    aot_log_warning(aot)("Not publishing AOT-linked classes for the custom system class loader: %s", reason);
  } else {
    log_info(aot)("Custom system class loader descriptor not recorded: %s", reason);
  }
  return AOT_LOADER_DECLINED;
}

jint AOTCustomSystemLoaderLinker::register_loader(Handle loader, Handle profile, objArrayHandle search_order,
                                                  Handle parent, objArrayHandle bypass, bool has_transformer, TRAPS) {
  bool training = AOTLinkCustomSystemLoaderClasses && CDSConfig::is_dumping_preimage_static_archive();
  bool replay = AOTLinkCustomSystemLoaderClasses && is_replay();
  if (!training && !replay) {
    return AOT_LOADER_NOT_APPLICABLE;
  }
  ResourceMark rm(THREAD);

  // Caller checks. A call that fails them is not the registration of the system
  // loader: it is refused, and neither consumes the registration nor changes an existing state.
  if (_registration_started) {
    return refuse_call("the system class loader has already registered");
  }
  // Between initPhase2 and the end of initPhase3: the system loader is being constructed.
  if (!Universe::is_module_initialized() || _registration_deadline_passed ||
      SystemDictionary::java_system_loader() != nullptr) {
    return refuse_call("not called during the construction of the system class loader");
  }
  if (SystemDictionary::is_builtin_app_class_loader(loader()) || unsupported_configuration() != nullptr ||
      !loader()->klass()->name()->equals("com/intellij/util/lang/PathClassLoader") ||
      !SystemDictionary::is_builtin_app_class_loader(loader()->klass()->class_loader())) {
    return refuse_call("the loader is not the class named by java.system.class.loader");
  }
#if INCLUDE_JVMTI
  // The binding happens in initPhase3, in the JVMTI start phase.
  if (JvmtiEnvBase::get_phase() != JVMTI_PHASE_START) {
    return refuse_call("not called in the JVMTI start phase");
  }
#endif
  _registration_started = true;

  stringStream text;
  char* profile_name = profile.is_null() ? nullptr : java_lang_String::as_utf8_string(profile());
  const char* reason = encode_descriptor(loader, profile_name, search_order, parent, bypass, has_transformer,
                                         &text, THREAD);
  if (reason != nullptr) {
    return decline(reason, replay);
  }

  if (training) {
    // Serialize registration with recording of loader constraints.
    MutexLocker ml(THREAD, SystemDictionary_lock);
    ClassLoaderData* loader_data = java_lang_ClassLoader::loader_data_acquire(loader());
    if (loader_data != nullptr && loader_data->klasses() != nullptr) {
      return decline("the loader already has classes before training registration", false);
    }
    _descriptor = new LoaderDescriptor(text.base());
    _bound_loader = OopHandle(Universe::vm_global(), loader());
    Atomic::release_store(&_state, RECORDED);
    Atomic::release_store(&_registered_in_training, true);
    log_info(aot)("Recorded the custom system class loader descriptor (%d search entries)",
                  _descriptor->_entries.length());
    return AOT_LOADER_RECORDED;
  }

  AOTLinkedClassTable* table = AOTLinkedClassTable::for_static_archive();
  Array<char>* recorded = table->custom_system_loader()->descriptor();
  if (recorded == nullptr || strcmp(recorded->data(), text.base()) != 0) {
    stringStream mismatch;
    mismatch.print("loader descriptor mismatch: ");
    describe_mismatch(recorded != nullptr ? recorded->data() : "", text.base(), &mismatch);
    return decline(mismatch.base(), replay);
  }

  Array<InstanceKlass*>* classes = table->custom_system_loader()->classes();
  stringStream install_reason;
  if (!can_publish(table, table->custom_system_loader()->loader_klass(), loader, &install_reason, THREAD)) {
    return decline(install_reason.base(), replay);
  }
  if (JvmtiExport::should_post_class_file_load_hook()) {
    return decline("ClassFileLoadHook is enabled", replay);
  }
  Handle protection_domain = default_domain(loader, THREAD);
  if (protection_domain.is_null()) {
    return decline("the default ProtectionDomain of the loader is not available", replay);
  }

  if (AllowEnhancedClassRedefinition) {
    // Enhanced redefinition replaces the Klass of a redefined class (and may change its fields and supertypes);
    // archived classes not installed yet would still name the replaced one. The flag can only be set at startup
    // (command line, HotswapAgent); at run time it is only ever cleared (JFR).
    return decline("lazy installation is not supported with -XX:+AllowEnhancedClassRedefinition (enhanced "
                   "redefinition replaces redefined classes, which archived classes not yet installed would still name)",
                   replay);
  }
  stringStream marks_reason;
  if (!check_cp_marks(table, &marks_reason)) {
    // With other CP entries kept, linking a class could require installing other classes of the set at a time
    // when ordinary loading would not load them.
    stringStream reason;
    reason.print("lazy installation requires a cache with restricted CP entries: %s", marks_reason.base());
    return decline(reason.base(), replay);
  }

  // Point of no return: the names are pinned and the packages defined (PUBLISHING); the classes are installed on
  // request after PUBLISHED.
  _descriptor = new LoaderDescriptor(text.base());
  _bound_loader = OopHandle(Universe::vm_global(), loader());
  Atomic::release_store(&_state, PUBLISHING);
  aot_log_info(aot)("Binding %d AOT-linked class(es) in the custom system class loader, installed on request", classes->length());
  publish(table, loader, protection_domain, THREAD);
  Atomic::release_store(&_state, PUBLISHED);
  aot_log_info(aot)("Bound %d AOT-linked class(es) in the custom system class loader", classes->length());
  return AOT_LOADER_PUBLISHED;
}

// Binding of the system loader from ClassLoader.initSystemClassLoader (jdk.internal.misc.CDS, protocol v1).
bool AOTCustomSystemLoaderLinker::is_binding_applicable() {
  bool training = AOTLinkCustomSystemLoaderClasses && CDSConfig::is_dumping_preimage_static_archive();
  bool replay = AOTLinkCustomSystemLoaderClasses && is_replay();
  return (training || replay) && !_registration_started && !_registration_deadline_passed &&
         SystemDictionary::java_system_loader() == nullptr;
}

// The JDK could not obtain a valid descriptor from the loader (the protocol method failed or returned
// an invalid result). Before the point of no return: the set is declined (training: nothing recorded).
void AOTCustomSystemLoaderLinker::decline_binding(const char* reason) {
  if (!is_binding_applicable()) {
    log_info(aot)("Ignored a binding failure of a custom class loader: %s", reason);
    return;
  }
  _registration_started = true;
  decline(reason, AOTLinkCustomSystemLoaderClasses && is_replay());
}

static void invalidate_record(const char* reason) {
  if (Atomic::cmpxchg(&_state, RECORDED, DECLINED) == RECORDED) {
    log_info(aot)("Custom system class loader descriptor invalidated: %s", reason);
  }
}

void AOTCustomSystemLoaderLinker::maybe_invalidate_before_constraint(InstanceKlass* ik) {
  if (!WhiteBoxAPI || Atomic::load_acquire(&_state) != RECORDED) {
    return;
  }
  const char* value = Arguments::get_property("jdk.test.aot.invalidateBeforeConstraint");
  ResourceMark rm;
  if (value != nullptr && strcmp(ik->external_name(), value) == 0) {
    invalidate_record("injected between a loader classification and its constraint (WhiteBoxAPI)");
  }
}

bool AOTCustomSystemLoaderLinker::check_mutation(Handle loader, jint kind, objArrayHandle new_order, TRAPS) {
  RegistrationState state = Atomic::load_acquire(&_state);
  if ((state != RECORDED && state != PUBLISHING && state != PUBLISHED) || loader() != bound_loader()) {
    return true;
  }
  ResourceMark rm(THREAD);
  const char* incompatible = nullptr;
  if (kind == AOT_LOADER_APPEND) {
    return true;
  } else if (kind == AOT_LOADER_RESET) {
    int n = _descriptor->_entries.length();
    if (new_order.is_null() || new_order->length() < n) {
      incompatible = "reset() does not keep the registered search order as a prefix";
    } else {
      for (int i = 0; i < n && incompatible == nullptr; i++) {
        oop e = new_order->obj_at(i);
        if (e == nullptr || strcmp(java_lang_String::as_utf8_string(e), _descriptor->_entries.at(i)) != 0) {
          incompatible = "reset() does not keep the registered search order as a prefix";
        }
      }
    }
  } else {
    incompatible = "setTransformer() after registration";
  }
  if (incompatible == nullptr) {
    return true;
  }
  if (state == RECORDED) {
    invalidate_record(incompatible);
    return true;
  }
  log_info(aot)("Refused a change of the custom system class loader: %s", incompatible);
  return false;
}

// Deadline, right after the VM caches the system class loader.
void AOTCustomSystemLoaderLinker::check_registration(TRAPS) {
  _registration_deadline_passed = true;
  if (!AOTLinkCustomSystemLoaderClasses) {
    return;
  }
  oop system_loader = SystemDictionary::java_system_loader();
  if (Atomic::load_acquire(&_state) == RECORDED && system_loader != bound_loader()) {
    Atomic::cmpxchg(&_state, RECORDED, DECLINED);
    log_info(aot)("Custom system class loader descriptor dropped: the registered loader is not the system loader");
    return;
  }
  if (!is_replay()) {
    return;
  }
  if (_state == PUBLISHED) {
    if (system_loader != bound_loader()) {
      vm_exit_during_initialization("AOT-linked classes were published in a loader that is not the system class loader");
    }
    return;
  }
  if (_state == NOT_REGISTERED) {
    if (RequireSharedSpaces) {
      aot_log_error(aot)("The AOT cache requires the custom system class loader to register, but it did not");
      vm_exit_during_initialization("Unable to use AOT cache.", nullptr);
    }
    aot_log_warning(aot)("Not publishing AOT-linked classes for the custom system class loader: it did not register");
  }
  // DECLINED was reported by register_loader().
}

oop AOTCustomSystemLoaderLinker::registered_loader() {
  return bound_loader();
}

bool AOTCustomSystemLoaderLinker::is_prelinked(InstanceKlass* ik) {
  if (!ik->defined_by_other_loaders()) {
    return false;
  }
  StateTable* published = Atomic::load_acquire(&_published);
  if (published == nullptr) {
    return false;
  }
  bool* prelinked = published->get(ik);
  // Called while a set class is linked (link_class_impl, check_linking_constraints): it must not be
  // linked before every class that its archived metadata refers to is installed.
  assert(prelinked == nullptr || Atomic::load_acquire(&_state) == PUBLISHED,
         "AOT-linked class %s of the custom system loader is linked before its publication completed",
         ik->external_name());
  return prelinked != nullptr && *prelinked;
}

void AOTCustomSystemLoaderLinker::log_linking(InstanceKlass* ik, bool tables_from_cache) {
  if (!ik->defined_by_other_loaders() || !log_is_enabled(Debug, aot, link)) {
    return;
  }
  StateTable* published = Atomic::load_acquire(&_published);
  if (published == nullptr) {
    return;
  }
  bool* prelinked = published->get(ik);
  if (prelinked != nullptr) {
    ResourceMark rm;
    // Verification constraints are always checked at link (InstanceKlass::link_class_impl); prelink keeps the
    // bytecode verification of the assembly and, for prelinked classes, the vtable/itable of the AOT cache.
    log_debug(aot, link)("custom %s linked: verification constraints checked now (%d), bytecodes verified %s, vtable/itable %s",
                         ik->external_name(), RunTimeClassInfo::get_for(ik)->num_verifier_constraints(),
                         ik->verified_at_dump_time() ? "during assembly" : "now",
                         tables_from_cache ? "from the AOT cache" : "initialized now");
  }
}
