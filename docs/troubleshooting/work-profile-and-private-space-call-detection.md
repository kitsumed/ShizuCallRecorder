---
description: Workaround steps that may allow ShizuCallRecorder to detect calls from a Work Profile or Private Space.
---
# Detecting Calls from a Work Profile or Private Space

By default, Android isolates Work Profiles (managed by apps like [Insular](https://secure-system.gitlab.io/Insular/) or [Shelter](https://github.com/achalmgucker/Shelter)) and [Private Space](https://source.android.com/docs/security/features/private-space) from your main profile. ShizuCallRecorder is not specifically designed around multi-profile setups, so these steps are simply workarounds that were reported to work in specific scenarios by our users and as such may not work on all Android versions or OEMs.

You will find below known steps for different call detection methods.

## InCallService
You can try the following options:

### Option 1: Work Profile Settings
If you manage your own Work Profile and can configure your own policies:
- Install ShizuCallRecorder in **both** your main profile and your Work Profile. **Do not configure or open ShizuCallRecorder in your work profile**.
- Add to the allowlist `com.kitsumed.shizucallrecorder` as a cross-profile package.
- On your phone, go to: **Settings** > **Apps** > **Special app access** > **Connected work & personal apps**, select ShizuCallRecorder, and give the permission.

### Option 2: Using ADB (Work Profile & Private Space)
If Option 1 is not possible or if you do not wish to install our application two time, you can try granting the permissions via ADB from your main profile (generally `user 0`):
- **Try appops only first (Least Privilege):**
  `adb shell appops set --user 0 com.kitsumed.shizucallrecorder INTERACT_ACROSS_PROFILES allow`
- **Fallback if it still does not work:**
  `adb shell pm grant --user 0 com.kitsumed.shizucallrecorder android.permission.INTERACT_ACROSS_USERS`

> [!NOTE]
> **Why this may work?** In a cross-profile scenario on AOSP, Android Telecom service (`InCallController`) blocks binding attemps to a service declared in the main-profile unless the app holds `INTERACT_ACROSS_PROFILES` appops or `INTERACT_ACROSS_USERS` permission. You can see this check in the [source code (Android 17 exemple)](https://cs.android.com/android/platform/superproject/+/android17-qpr2-release:packages/services/Telecomm/src/com/android/server/telecom/InCallController.java;l=2631-2659). Keep in mind that OEM modifications or future Android updates may change and break this behavior.

## Other Call Detection Methods
> Behavior varies across Android versions and OEMs, so this information may become outdated.
- **NotificationListener:** Work Profile notifications may be detected without extra permissions unless blocked by the Work Profile policies (MDM). Private Space notifications are generally not visible.
- **Phone State:** May reacts to cellular calls across profiles, may also need [InCallService Option 2 permissions](#option-2-using-adb-work-profile-private-space).