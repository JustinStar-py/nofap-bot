# Security model / threat analysis (alpha)

## Threat model

Owner of a personal POCO C75 who may impulsively try Settings, Quick Settings, battery-saver,
force stop, clone apps, reboot, ADB, or reset in recovery. Attacker may have physical control
and know the PIN. No unprivileged Android app, even a Device Owner DPC, can control bootloader,
OEM recovery, hardware power key, or guarantee the screen backlight never activates.

## What persists independent of app process

With successful **fully managed Device Owner** provisioning and explicit arming:

- Device-owner identity, management app uninstall protection and restrictions in Android system.
- DevicePolicyManager user restrictions: debugging, adding users, Safe Mode, manual date/time.
- `setUserControlDisabledPackages` prevents some manual control operations.
- Suspended apps and lock-task allowlist (subject to Android and OEM behavior).

On reboot, `LOCKED_BOOT_COMPLETED` triggers reconcile from device-protected storage; the
receiver does **not** guarantee the launcher is drawn before all other system surfaces. The
persistent DPM policies close the common 'uninstall before service starts' route. Recovery,
bootloader unlocking and physical factory reset remain outside APK guarantees.

## Night 23:00-05:00

- On night transition: choose DPC as managed home, keep only safe dialer/emergency-dialer/SMS/alarm
  paths allowlisted, suspend third-party launcher apps where supported, disable SystemUI quick shade,
  enter Lock Task on DPC activity, and call `lockNow()` to turn off the screen once.
- Pressing power WILL still wake display/Android keyguard; this is a physical/OS boundary.
  A black emergency-communications screen is the supported compromise. Do not promise a
  permanently unlightable display. If the screen is truly never usable, initiating SMS to
  arbitrary numbers is impossible. Never suppress emergency calling.
- Dialing uses system ACTION_DIAL (the number-entry screen starts in our app, outgoing
  call UI is Android's; unused `CALL_PHONE` permission is omitted). SMS send uses SmsManager;
  reading incoming SMS or embedding the entire call UI requires separate Default SMS/Dialer role
  implementations; **not included**.
- OEM caller UI, Ultra Battery Saver, full-screen alerts and lock-screen quick settings
  require real POCO/HyperOS 3 tests; not claimed blocked.

## Noon management ±30 minutes

- Region is fixed to `Asia/Tehran`, not the user's mutable system timezone.
- Online noon is requested from AlAdhan for the current Iranian local date and fixed Yazd coordinates
  (31.90 N, 54.37 E). A different response date or a deviation greater than 15 minutes from the
  offline Yazd solar-noon estimate is rejected. Cached entries from the former Tehran calculation
  are ignored.
- Noon management can change protected settings only while night rule is NOT active;
  the noon window itself never pauses locks.
- Physical recovery pathways cannot be limited to this noon interval.
- Full uninstall when Device Owner is active is **experimental**. The public method to
  relinquish ownership (`clearDeviceOwnerApp`) is deprecated and Android may retain policy.
  We show an explicit, warned, noon-gated request and do not claim success before checking.

## Recovery and fail-safe

- Trusted recovery password is PBKDF2-SHA256 (210k iterations, 24-byte salt), in CE
  app-private storage, never in DE/Direct Boot. Device-backed Keystore migration and
  remote attestation are future hardening options.
- 48h freedom starts from entered time; repeat entry before expiry is rejected, even
  if prayer window is open. Reuse after expiry only in a *later permitted noon window*.
  The first use can occur at any time, including at night.
- DPM static protections remain active during grace (app cannot be uninstalled).
- Detection of same-boot clock rollback disables new redemptions, but cannot supply a
  perfect trusted clock offline across hardware reboot/factory reset.
- A real emergency escape must be validated with the chosen trusted person and with
  working cellular services. Do not make FRP/factory reset impossible.

## Known unimplemented or incomplete requirements

1. Full anti-bypass certification on HyperOS 3 / Android 16: requires device lab.
2. Cannot prevent power button from briefly lighting display or emergency system UI.
3. Full inbox and embedded call UI: requires Default Dialer + Default SMS roles.
4. Optional Cloudflare Families category DNS is implemented via DPM Private DNS. It is NOT a custom-site blacklist, VpnService, or non-bypassable traffic filter; DNS reachability / DoH override are not guaranteed.
5. Robust device-owner offboarding and full self-uninstall: deprecated API needs testing.
6. Guarded exact-time transitions depend on exact alarm permission and OEM timing.
7. Production-grade audit/telemetry and full end-to-end instrumentation tests.

## Sources

- https://developer.android.com/work/dpc/dedicated-devices/lock-task-mode
- https://developer.android.com/reference/android/app/admin/DevicePolicyManager
- https://developer.android.com/privacy-and-security/direct-boot
- https://developer.android.com/work/dpc/dedicated-devices