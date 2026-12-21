# The release build minifies with R8. These keep rules cover code reached only by reflection,
# which R8 cannot see and would otherwise strip — crashing the release build but not the debug
# one CI also builds.

# ViewModels are built by androidx's default factory, which calls the Application constructor
# by reflection. Without this, R8 removes that constructor and the provisioning screen crashes
# the moment it is opened in a release build.
-keepclassmembers class * extends androidx.lifecycle.AndroidViewModel {
    <init>(android.app.Application);
}
