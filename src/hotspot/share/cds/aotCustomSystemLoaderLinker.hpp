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

#ifndef SHARE_CDS_AOTCUSTOMSYSTEMLOADERLINKER_HPP
#define SHARE_CDS_AOTCUSTOMSYSTEMLOADERLINKER_HPP

#include "memory/allStatic.hpp"
#include "oops/oopsHierarchy.hpp"
#include "runtime/handles.hpp"
#include "utilities/exceptions.hpp"
#include "utilities/macros.hpp"

class AOTLinkedClassTable;
class ConstantPool;
class InstanceKlass;
class ResolvedFieldEntry;
class ResolvedMethodEntry;
template <typename T> class Array;

// AOT support for a custom system class loader.
//
// Training binds the loader instance and records its descriptor.
// Assembly selects compatible classes without constructing the loader, and
// removes selected classes from the unregistered dictionary.
// Replay binds the constructed loader through protocol v1 before it becomes
// the system loader. Classes are installed on request with their supertypes;
// their archived CP entries name only themselves, their supertypes and builtin
// classes. If installation fails or a ClassFileLoadHook is active, the loader
// defines the class from bytes on the ordinary path.
class AOTCustomSystemLoaderLinker : AllStatic {
public:
  // Loader type used in archived loader constraints, alongside the builtin types.
  static const char LOADER_TYPE = 4;

  static oop registered_loader() NOT_CDS_RETURN_(nullptr);

  // -1: holder is outside this mechanism; 0: do not archive; 1: deterministic.
  static int class_resolution_determinism(InstanceKlass* holder,
                                         InstanceKlass* target) NOT_CDS_RETURN_(-1);
  static bool allows_member_entries(InstanceKlass* holder,
                                    const ResolvedMethodEntry* entry = nullptr) NOT_CDS_RETURN_(false);
  static bool can_archive_field_entry(ConstantPool* src_cp, ResolvedFieldEntry* entry) NOT_CDS_RETURN_(false);
  static bool can_archive_method_entry(ConstantPool* src_cp, ResolvedMethodEntry* entry) NOT_CDS_RETURN_(false);
  // A class of the registered loader in training (training: that loader; assembly: the preimage flag), whether or not
  // it is linked later. Classes of other custom loaders follow the upstream policy.
  static bool is_trained_class(InstanceKlass* holder) NOT_CDS_RETURN_(false);

  // Enforce archived-name ownership unless the class has been withdrawn.
  static void before_definition(Symbol* name, Handle loader, TRAPS) NOT_CDS_RETURN;
  static InstanceKlass* find_or_restore(Symbol* name, Handle loader, TRAPS) NOT_CDS_RETURN_(nullptr);
  static void check_loaded_class(Symbol* name, Handle loader,
                                 InstanceKlass* k, TRAPS) NOT_CDS_RETURN;

  // Repair references missed by redefinition while the class was outside CLD lists.
  static void adjust_for_redefinitions(InstanceKlass* ik) NOT_CDS_RETURN;

  // True during the installation phase in which loader code must not run.
  DEBUG_ONLY(static bool is_restoring() NOT_CDS_RETURN_(false);)

  // Reuse of archived linking results. Verification constraints are still checked.
  static bool is_prelinked(InstanceKlass* ik) NOT_CDS_RETURN_(false);
  static void log_linking(InstanceKlass* ik, bool tables_from_cache) NOT_CDS_RETURN;

  // Training.
  static bool is_defined_by_supported_loader(InstanceKlass* ik) NOT_CDS_RETURN_(false);
  static bool is_supported_loader(oop loader) NOT_CDS_RETURN_(false);
  static void maybe_invalidate_before_constraint(InstanceKlass* ik) NOT_CDS_RETURN;

  // Assembly.
  static void note_trained_class(InstanceKlass* ik) NOT_CDS_RETURN;
  static void request(InstanceKlass* ik, Array<int>* cp_indices, TRAPS) NOT_CDS_RETURN;
  static void finish_requests(TRAPS) NOT_CDS_RETURN;
  static void select_candidates() NOT_CDS_RETURN;
  static bool is_candidate(InstanceKlass* src_ik) NOT_CDS_RETURN_(false);
  static bool try_preresolve_klass_entry(ConstantPool* buffered_cp,
                                       int cp_index) NOT_CDS_RETURN_(false);
  static void write_to_archive(AOTLinkedClassTable* table) NOT_CDS_RETURN;
  static bool has_candidates() NOT_CDS_RETURN_(false);

  // Transfer the descriptor from training to assembly.
  static Array<char>* archive_recorded_descriptor() NOT_CDS_RETURN_(nullptr);
  static void set_recorded_descriptor(Array<char>* descriptor) NOT_CDS_RETURN;

  // Binding and mutation checks called through jdk.internal.misc.CDS.
  static jint register_loader(Handle loader, Handle profile, objArrayHandle search_order,
                              Handle parent, objArrayHandle bypass,
                              bool has_transformer, TRAPS) NOT_CDS_RETURN_(0);
  static bool check_mutation(Handle loader, jint kind,
                             objArrayHandle new_order, TRAPS) NOT_CDS_RETURN_(true);
  static bool is_binding_applicable() NOT_CDS_RETURN_(false);
  static void decline_binding(const char* reason) NOT_CDS_RETURN;

  // Archive validation and the system-loader registration deadline.
  static bool validate_runtime_configuration(const char* file_type) NOT_CDS_RETURN_(true);
  static void check_registration(TRAPS) NOT_CDS_RETURN;

  // WhiteBox support and fault injection, enabled only through WhiteBoxAPI.
  static jint restore_control(jint op) NOT_CDS_RETURN_(-1);

  // Restore state and InstanceKlass initialization state without installation.
  static jint class_state(Symbol* name) NOT_CDS_RETURN_(-1);

  // Visibility in CLD, mirror, dictionary and hierarchy.
  static jint class_info_for_testing(Symbol* name,
                                    JavaThread* current) NOT_CDS_RETURN_(-1);

  // Constraint entry: 0 absent, 1 without a class, 2 with a class.
  static jint constraint_state(Symbol* name) NOT_CDS_RETURN_(-1);

  // Old-method bits: 1 vtable, 2 itable, 4 CP cache, 8 array vtables.
  // Returns -1 if the name does not belong to the set.
  static jint old_method_entries_for_testing(Symbol* name) NOT_CDS_RETURN_(-1);

private:
  static InstanceKlass* restore_class(int index, Handle loader, TRAPS);
  static void continue_install(int index, InstanceKlass* ik, Handle loader, TRAPS);
  static InstanceKlass* restore_claimed(InstanceKlass* ik, Handle loader,
                                        Handle protection_domain, TRAPS);
  static InstanceKlass* define_restored(InstanceKlass* ik, Handle loader, TRAPS);
};

#endif // SHARE_CDS_AOTCUSTOMSYSTEMLOADERLINKER_HPP
