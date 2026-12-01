JBR-10798: experimental AOT caches with custom system class loaders

This is JBR-specific coverage and is intentionally kept under test/jdk/jb,
outside the upstream HotSpot test suite.

Run with a JBR build containing AOTAllowCustomSystemClassLoader:
  make test TEST="test/jdk/jb/hotspot/aot/customSystemLoader"
The standard native test build supplies the two JVMTI test agents.

Coverage:
  AOTCustomSystemLoaderOption: opt-in defaults, unlock and argument order.
  CustomSystemLoaderAssemblyIsolation: loader initialization across AOT phases.
  CustomSystemLoaderDefaultArchive: default/static/dynamic archives, loader
    compatibility and early builtin-app lambdas during system-loader creation.
  CustomBootIndyFallback: bootstrap-unnamed invokedynamic fallback.
  CustomSystemLoaderEarlyJVMTI: early agents, rejection and automatic fallback.
  CustomSystemLoaderServices: runtime search-path append and instrumentation.

Services here means Instrumentation/JVMTI services, not ServiceLoader lookup.
Custom-defined classes are not AOT-linked by this feature.
SimpleCusty.java is an unchanged upstream test fixture copied locally to avoid
cross-suite test-source dependencies; its original copyright is retained.
