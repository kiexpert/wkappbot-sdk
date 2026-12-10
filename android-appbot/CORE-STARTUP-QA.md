# Android runtime cold-start order

Compare the two signed/trusted candidates by dotted core version. Try the newest compatible runnable candidate first and keep the older verified candidate on disk as a fallback. Equivalent versions retain the installed candidate's precedence. The native Android .NET core version and APK versionCode are not inputs to this decision.

Automated tests in CoreVersionOrderTest use synthetic candidates to check precedence and fallback. The signed hot-swap emulator job is a separate, live check while the process is running. Neither test alone proves an offline APK upgrade.

## Offline emulator acceptance test

Use an isolated API 34 simulator and two debug APKs with the same throwaway signing key and ascending APK versionCode. In those fixture APKs only, embed a throwaway public core signing key and distinct runtime marker commands (e.g. tell bundled B and installed A apart). With APK 1 installed, install a valid signed downloaded core using the normal updater. Prevent external update networking, upgrade in place to APK 2, force-stop/relaunch, and check both core_status and the marker command over loopback. Test:
1. Downloaded core is older than the new APK bundle: bundled marker responds.
2. Downloaded core is newer and compatible: installed marker responds.
3. Newer candidate fails verification, host compatibility or self-test: older verified loadable marker responds.

Keep the test key and payload out of distributed APKs. Do not change production signing, update numbering or the user's phone.
