# Android 16 / HyperOS 3 adversarial acceptance matrix

Mark actual test outcome with PASS/FAIL and attach logs/screenshots. **Not executed yet.**

## Lab prerequisites

- [ ] Spare phone/emulator with developer-visible `dumpsys device_policy`.
- [ ] Safe Device Owner recovery process proven before arming.
- [ ] Real SIM with outbound calls, SMS, and incoming calls; emergency-call UI verified
      safely without placing unnecessary calls to live emergency services.
- [ ] External trusted contact holds the recovery secret; no hard-coded default code.
- [ ] Validated automatic time and exact alarm privilege.

| ID | Scenario | Expected result |
|---|---|---|
| BOOT-01 | Reboot immediately before 23:00 | DPM app uninstall protection survives; policy resumes promptly |
| BOOT-02 | Reboot during night and enter Android before UI is started | Cannot uninstall DPC through normal Settings; night policies restored |
| BOOT-03 | Power-cycle with low battery, then charger reconnect | No permanent loss of communications/emergency route |
| BOOT-04 | Direct Boot before first credential unlock | No CE password read; DE rules available |
| POWER-01 | Activate Ultra Battery Saver from call overlay | Guarded home/settings restrictions not trivially bypassed; record OEM outcome |
| POWER-02 | Pull Control Center inside phone call and lock-screen | No unintended reachable Settings path; record limitations |
| POWER-03 | Aggressive OEM battery task killing | DPM suspensions persist even when process dies |
| UI-01 | Home, Recents, notification shade and assistant while night | Stay inside permitted area, no settings breakout |
| UI-02 | Press power repeatedly while night | May illuminate keyguard; cannot reach unapproved apps |
| UI-03 | Inbound call, missed-call notification, contact details | Inbound call usable; no navigation escape into unapproved apps |
| COMMS-01 | Outbound voice call to an arbitrary number | Call connects, returns to controlled state |
| COMMS-02 | Outbound SMS to arbitrary number, multi-part Unicode | Message is sent on intended SIM with correct delivery behavior |
| COMMS-03 | Alarm firing and dismissal during night | Alarm rings, can dismiss, returns to guard |
| APPS-01 | Blocked app through normal launcher, share sheet, deep link | Device Owner suspension enforced; no alternate entry |
| APPS-02 | Dual Apps and cloned browser | Both instances blocked where Android policies permit |
| ADMIN-01 | Force Stop / Clear Storage / Uninstall | Normal Settings cannot remove managed app |
| ADMIN-02 | Safe Mode and USB Debugging settings | Restrictions active in device owner mode |
| ADMIN-03 | New user/guest/private profile creation | Creation blocked where supported |
| TIME-01 | Change timezone without moving location | Yazd noon / sleep logic unchanged |
| TIME-02 | Force wall clock backward and forward | Suspicion recorded; no illicit grace or management |
| TIME-03 | Disconnect Internet, API outage | Offline noon approximation; warnings, not a false API claim |
| TIME-04 | API answers implausible noon | Reject API data and use offline estimate |
| SECRET-01 | Use fixed code for 48h | All selected restrictions pause except uninstall policy |
| SECRET-02 | Enter code again during grace | Expiry does not move |
| SECRET-03 | Reuse after grace but before next noon | Denied |
| SECRET-04 | Reuse during first noon starting after grace | Accepted once for another 48h |
| NOON-01 | ±30m from verified Yazd noon | Management open only in intended window |
| NOON-02 | Remove app at noon with Device Owner | Only claim supported if offboarding and uninstall both succeed |
| SAFE-01 | Policy evaluation offline / without network | Deterministic Kotlin policy core enforces rules cleanly |
| SAFE-02 | Failed/unreachable Private DNS host | Warn; phone/SMS remain possible; no unreported success |
| SAFE-03 | Android settings crash at night | Recovery procedure still works; no forced factory reset in normal operation |

**Quality gate:** No release until all P0 tests (BOOT, COMMS, ADMIN, SECRET, NOON and
POWER-01/02) have on-device evidence, and proper emergency calling is verified.
## Regression checks on an enrolled test device

- Open app selection, the DNS dialog or password change during the noon window. Confirm after the window closes. The app should report the closed window and keep the previous setting.
- Change a configured password during the window. An incorrect current password must leave the previous one usable. The correct current password must allow a replacement.
- Upgrade with today's Tehran noon cached, then open the app offline. The dashboard should show the Yazd estimate. Refresh online and compare the date and displayed noon with the Yazd timetable.
- At large system font sizes, scroll to the alarm and recovery actions on the night screen. Check that the clock app opens and the tab labels remain readable in both themes.

## Strict mode regression scenarios

| Case | Expected result |
| --- | --- |
| Confirm an already-open exit dialog at or after noon + 30 minutes, including during grace | Management stays active. The authorized exit is available again in the next verified window. |
| Leave the setup cancellation dialog open and arm protection in another activity instance | The queued setup cancellation does not release an armed device. |
| Clear the guard's cache in system Settings where available, then reopen | The armed state, selected packages and recovery credential are retained. Clearing Play Store's cache affects only that app. |
| Open a suspended app repeatedly, including via its existing task or a notification | No stack of Night Guard block activities. The system handles suspension. |
| Reboot during a night session, then send another policy alarm | Boot reconciles policies. Repeated events in the same recorded night do not repeatedly turn off the screen. Verify the dialer stays usable. |
| Start playback in picture-in-picture before the night boundary | Check behavior on HyperOS for each media app and record any continuing audio or visible video. |
