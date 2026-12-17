JBR-10798: experimental AOT caches with custom system class loaders

This is JBR-specific coverage and is intentionally kept under test/jdk/jb,
outside the upstream HotSpot test suite.

Run with a JBR build containing AOTAllowCustomSystemClassLoader:
  make test TEST="test/jdk/jb/hotspot/aot/customSystemLoader"
The standard native test build supplies the JVMTI test agents.

Coverage:
  AOTCustomSystemLoaderOption: opt-in defaults, unlock and argument order.
  CustomSystemLoaderAssemblyIsolation: loader initialization across AOT phases.
  CustomSystemLoaderDefaultArchive: default/static/dynamic archives, loader
    compatibility and early builtin-app lambdas during system-loader creation.
  CustomBootIndyFallback: bootstrap-unnamed invokedynamic fallback.
  CustomSystemLoaderEarlyJVMTI: early agents, rejection and automatic fallback.
  CustomSystemLoaderServices: runtime search-path append and instrumentation.
  PathClassLoaderAOT*: AOT-linked classes of the IntelliJ PathClassLoader as the
    system loader (-XX:+AOTLinkCustomSystemLoaderClasses, the SYSTEM set). The
    set is assembled with restricted CP entries (a class's archived entries name
    only itself, its supertypes and builtin classes; every class carries the mark,
    checked before the names are pinned) and installed on request: linking,
    prelink and verification constraints, the CP policy and its marks, pinning,
    definitions from bytes, packages, binding and restore failures,
    redefinition, JVMTI agents at startup and late, JDWP, JVMCI, training data,
    module option mismatch, search entry encoding.
    A failed archive installation withdraws the class. If ClassFileLoadHook
    is enabled at binding the set is declined. A hook enabled later sends
    uninstalled classes through ordinary loading from their class files.
    A startup recording (-XX:StartFlightRecording) adds jdk.jfr to the module
    graph. A cache built without the matching module option can be refused.
    Starting a recording with a matching cache does not by itself withdraw
    SYSTEM classes, because the JFR environment has no ClassFileLoadHook callback.
    Method entries with reference signatures and reference fields defined outside
    the set are resolved normally so the VM establishes loader constraints.
    Caches written with the previous CP policy are declined before binding.
  UnregisteredVerificationConstraints: run-time check of the verification
    constraints of classes of other custom loaders.
The PathClassLoaderAOT* tests need the real loader JAR and are skipped without it:
  -vmoption:-Dpathclassloader.jar=<IntelliJ util-class-loader + boot JAR>
Test-only fault injections (-Djdk.test.aot.*) take effect only with -XX:+WhiteBoxAPI.
injectPublicationFailureAfter forces a fatal exit after dictionary insertion
to exercise the runtime exit path. Ordinary installation failures are recoverable.

Services here means Instrumentation/JVMTI services, not ServiceLoader lookup.
Without -XX:+AOTLinkCustomSystemLoaderClasses, custom-defined classes are not
AOT-linked by this feature.
SimpleCusty.java is an unchanged upstream test fixture copied locally to avoid
cross-suite test-source dependencies; its original copyright is retained.
