# AndroidJUnitRunner calls Trace before the target app installs legacy multidex.
-keep class androidx.tracing.Trace { *; }

# ActivityScenario launches these activities in a separate test process on Dalvik.
-keep class androidx.test.core.app.InstrumentationActivityInvoker$* { *; }
