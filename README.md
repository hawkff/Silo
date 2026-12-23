# Silo

[<img src="docs/badges/obtainium.png" height="48" alt="Get it on Obtainium">](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22xyz.serenitty.silo%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fhawkff%2FSilo%22%2C%22author%22%3A%22hawkff%22%2C%22name%22%3A%22Silo%22%7D)

SHA-256 of the signing certificate:

```
05:83:C1:95:A5:61:55:B1:3E:3E:D9:C2:50:F6:58:71:C8:05:D9:8E:26:D9:FD:3A:B7:3F:2E:B8:DB:A2:3D:6B
```

Silo manages an Android work profile. You can run a second copy of an app
with its own accounts and data, and freeze work apps while you don't use them.
If you make Silo the device owner of a phone, it can also freeze apps outside
a work profile and restrict USB file transfer for the whole device.

Silo is a fork of [Shelter](https://gitea.angry.im/PeterCxy/Shelter).

| | | | |
| :-: | :-: | :-: | :-: |
| <img src="docs/screenshots/personal-apps.png" width="200" alt="Personal tab listing personal apps with their package names"> | <img src="docs/screenshots/work-apps.png" width="200" alt="Work tab listing cloned work apps, two of them marked Frozen"> | <img src="docs/screenshots/app-actions.png" width="200" alt="Actions sheet for a work app with clone, freeze, launch, Auto freeze and permission options"> | <img src="docs/screenshots/work-profile-security.png" width="200" alt="Work profile security screen with restriction switches and always-on VPN settings"> |
| Personal apps | Work apps | App actions | Work profile security |

## Contents

- [Setup](#setup)
- [Updates](#updates)
- [Features](#features)
- [Apps in both profiles](#apps-in-both-profiles)
  - [Separate copies](#separate-copies)
- [Freezing](#freezing)
  - [After a restart](#after-a-restart)
- [Sharing between profiles](#sharing-between-profiles)
- [Work profile security](#work-profile-security)
  - [Strict isolation](#strict-isolation)
- [Block metered data](#block-metered-data)
- [Firewall](#firewall)
- [VPN](#vpn)
- [Backups](#backups)
- [Device owner mode](#device-owner-mode)
- [Build from source](#build-from-source)
- [License](#license)

## Setup

Open Silo and read the setup pages. Silo asks Android to create a work profile
and becomes its profile owner. Inside the work profile, that role gives Silo
control similar to a device admin. Outside it, Silo has no such control. Silo
asks for permissions outside the work profile when you turn on a feature that
needs them.

## Updates

In Settings, scroll to About and tap **Check latest release** under Version.
Your browser opens the [latest release][latest] on GitHub so you can compare
it with the installed version. Silo has no internet permission and doesn't
check for updates in the background. Use Obtainium for automatic checks.

[latest]: https://github.com/hawkff/Silo/releases/latest

## Features

The table compares Silo with
[Shelter 1.9.1](https://gitea.angry.im/PeterCxy/Shelter) and
[Insular 6.4.2](https://gitlab.com/secure-system/Insular).

| Feature | Silo | Shelter | Insular |
| --- | :-: | :-: | :-: |
| Clone apps into a work profile | ✅ | ✅ | ✅ |
| [Separate copies of an app](#separate-copies) in one profile | ✅ | ❌ | ❌ |
| Freeze and unfreeze work apps | ✅ | ✅ | ✅ |
| Unfreeze-and-launch home screen shortcut | ✅ | ✅ | ✅ |
| Freeze marked apps with one tap | ✅ | ✅ | ✅ |
| Auto freeze on screen lock | ✅ | ✅ | Partial, through Greenify |
| Freeze notification after launch | ✅ | ❌ | ✅ |
| Quick Settings tile | ✅ | ❌ | ❌ |
| Work widgets and cross-profile interaction per app | ✅ | ✅ | ✅ |
| Cross-profile files | ✅ File Shuttle and picker, both opt-in | ✅ File Shuttle | ✅ Android's file picker |
| Block personal search of work contacts | ✅ | ✅ | ❌ |
| [Strict isolation](#strict-isolation) with settings restore | ✅ | ❌ | ❌ |
| Block screenshots, copying out and unknown sources in Work | ✅ | ❌ | ❌ |
| Block debugging | ✅ | ❌ | ✅ |
| Default permission policy for work apps | ✅ | ❌ | ❌ |
| Permission watcher | ✅ | ❌ | Partial, camera, microphone, SMS and location on refreeze |
| [Block metered data](#block-metered-data) per app | ✅ Android 9+ | ❌ | ❌ |
| Always-on VPN with lockdown for Work | ✅ | ❌ | ❌ |
| [Firewall](#firewall) for work apps without a VPN | ✅ | ❌ | ❌ |
| Web links across profiles | ✅ Both ways, opt-in, confirmed | Partial, Work to Personal, no switch | Partial, Work to Personal, no switch |
| Work calendar allowlist | ✅ | ❌ | ❌ All personal apps allowed |
| Encrypted settings export and automatic backups | ✅ | ❌ | ❌ |
| Freeze apps outside the work profile | ✅ As device owner | ❌ | ✅ Managed Mainland, set up over ADB |
| Restrict USB file transfer | ✅ As device owner | ❌ | ❌ |
| Choice of launcher icon | ✅ | ❌ | ❌ |
| No internet permission | ✅ | ✅ | ✅ F-Droid build |
| Minimum Android version | 7.0 | 7.0 | 8.1 |
| Target Android version | 17 | 14 | 14 |

## Apps in both profiles

The Personal and Work tabs list the apps installed in each profile. Turn on
**Show all apps** to include system services without launcher icons. Search
by name or package ID, then tap an app to open its actions. On Android 11
and later, Silo uses `QUERY_ALL_PACKAGES` to find these services.

- Clone an app to the other profile. Cloning installs the same package and
  doesn't copy the app's data.
- Touch and hold an app to select several. In Personal, clone them to Work. In
  Work, freeze, unfreeze or mark them with Auto freeze.
- Install an APK file into Work from the menu, or an .apks, .xapk or .apkm file
  with split APKs. Silo doesn't install the extra data files (OBB) that some
  .xapk files contain.
- Launch, freeze, unfreeze or uninstall an app.
- Let a work app show widgets in Personal. On Android 11 and later, you can
  also allow cross-profile interaction for it.
- Set each runtime permission of a work app to Allow, Deny or Default.
  Android doesn't let Silo allow location, camera, microphone or body sensors
  in a work profile on a personal phone. You can still deny them.

### Separate copies

Cloning gives you one copy of an app in each profile. For more, tap an app and
choose **Make a separate copy**. The copy is an app of its own in the same
profile, with its own accounts and data. You can make up to 36 copies of an app.

Silo gives a copy a new app ID and signs it with a key that stays on your phone.
Some apps notice that:

- Banking apps and games may not start or let you sign in.
- Notifications and Google sign-in may not work.
- Some services ban accounts that use changed apps.

App stores don't update copies. After the original app updates, open the copy's
actions and choose **Update this copy**. The copy keeps its data. If you
uninstall Silo, you can't update its copies any more.

## Freezing

A frozen app disappears from the launcher and can't run until you unfreeze it.

- Add an "Unfreeze and launch" shortcut to your home screen for any work app.
- Mark apps with Auto freeze. With the Auto freeze service on, Silo freezes a
  marked app you opened through "Unfreeze and launch" when you lock the
  screen. You can set a delay, and unlocking before it ends cancels the
  freeze.
- Turn on "Skip apps on screen" to keep an app such as a music player running
  past the lock. This needs usage access.
- Freeze all marked apps from the toolbar, a home screen shortcut or the
  Freeze marked apps tile in Quick Settings.
- Unfreeze all work apps at once after a confirmation.
- Turn on "Freeze notification on launch" for a work app. When you open that
  app through Silo, a notification with a Freeze app button appears.

### After a restart

Silo's own [firewall](#firewall) doesn't need this. Other firewalls that work
without a VPN, such as
[ShizuWall](https://github.com/AhmetCanArslan/ShizuWall), lose their rules when
the phone restarts. Turn on **Keep frozen after restart** in the actions of each
work app that you block with one. After a restart, Silo freezes those apps
before you first unlock the phone and shows a notification. Turn on your
firewall, then tap **Unfreeze**.

Silo can't see whether your firewall is on. An app that Android lets run before
the first unlock, such as an alarm clock, may connect before Silo freezes it.

## Sharing between profiles

Both file options start off.

- "Pick files and photos across profiles" lets file and photo pickers reach
  the other profile's files. Turning it off removes Silo's picker routes. It
  leaves Android's own picker options and access an app already got.
- File Shuttle lets you browse, copy and rename files between profiles in the
  Files app. When you turn it on, Silo asks for storage and overlay permissions
  in both profiles. File Shuttle isn't available on Android 10 or on low-memory
  devices.

Other settings:

- Block contact search stops personal apps from searching work contacts.
- The payment app placeholder adds a stub payment service to Personal. Android
  then lets you choose a contactless payment app in Work when Personal has
  none.

## Work profile security

Open Settings, then Work profile security. After each change, Silo reads the
state Android reports and tells you when Android didn't apply the change.

- Restrictions: block screenshots of work apps, block copying text out of
  Work, block debugging and block unknown sources. While Block unknown sources
  is on, Silo can't clone apps or install APK files into Work.
- Always-on VPN: pick a VPN app in Work and choose whether to block
  connections without VPN. See [VPN](#vpn).
- Links: two separate switches, both off at first. One offers Silo as a way to
  open web links from Work in Personal, the other from Personal in Work. Silo
  shows the full address and opens it after you confirm. The address is all
  that crosses.
- Work calendar in Personal, on Android 10 and later: choose which personal
  apps can read work calendar events, and revoke them later. The list starts
  empty.
- Lock and certificates: shows whether Work has its own lock and opens
  Android's settings to change it or to review trusted certificates. Silo
  doesn't install certificates.
- Permissions: set new permission requests from work apps to Ask or to Deny
  automatically. The permission watcher posts a notification with a Deny
  button when a work app gains a runtime permission.

### Strict isolation

Strict isolation starts off. To turn it on, open Settings › Work profile
security › Strict isolation. Review the changes and tap **Turn on**.

- Silo pauses cross-profile file sharing, web links, widgets and connected
  apps. Personal apps can't search work contacts or read work calendar events.
- Android blocks screenshots and screen recordings of work apps and stops
  you from copying text out of Work. It denies new runtime permission
  requests. Apps keep the permissions they already have.
- Silo locks the affected controls until you turn strict isolation off. Your
  VPN and metered data settings stay as they were.

Apps in Work can still communicate with each other. Android may offer its own
sharing options. Turning on strict isolation doesn't revoke access to files
you've already shared.

If every personal app has access to the work calendar, revoke that access
under **Work calendar in Personal** before you turn on strict isolation.

To turn it off, tap **Strict isolation** again and choose **Restore settings**.
Silo restores the previous settings and checks app signatures before it
restores access. You may need to add widgets again or reconnect apps.

## Block metered data

On Android 9 and later, open Work, tap an app, choose Permissions and turn on
**Block metered data**. This affects the work copy of that app. It needs no
root access, VPN or extra permissions.

Android decides which networks count as metered. The block usually covers
mobile data and any Wi-Fi network you mark as metered. **Unmetered Wi-Fi
still works.** Some phones offer separate Wi-Fi controls in Android's app
settings.

If the switch is unavailable because a work app is frozen, unfreeze the
affected app first. Android can drop a frozen app's data restriction when
you change another app's rule.

## Firewall

On Android 13 and later, Silo can keep chosen work apps off Wi-Fi and mobile
data. It uses Android's own firewall, so the VPN slot stays free.

Set it up once in More options › Firewall:

1. Install the helper. Silo has no internet permission, so this small app
   connects to wireless debugging on your phone for it. Silo contains the helper
   and signs it on your phone, so Play Protect may offer to scan it.
2. Pair it with the phone. Android shows a code, and a notification from Silo
   takes it.

Then turn off **Allow network access** in a work app's actions. When you install
an app in Work, Silo asks whether it gets network access. Without it, the app
stays frozen until the firewall blocks it.

Each change needs Wi-Fi for a moment. The helper turns wireless debugging on for
it and off again afterwards.

Android forgets the block when the phone restarts. Silo keeps blocked apps
frozen until you tap **Turn on firewall** in its notification.

- An app that Android lets run before the first unlock, such as an alarm clock,
  may connect before Silo freezes it.
- If an app store in Work installs a blocked app again while Silo is closed,
  open Silo to block it.
- A block also covers other apps that share the app's user ID.
- Silo doesn't block personal apps, because it can't freeze them after a
  restart.

## VPN

Silo's work profile is a separate Android profile, and Android gives each
profile its own VPN. GrapheneOS's Private Space works the same way.

How it works:

- Each profile (Personal, Work, Private Space, other users) has its own
  network policy and its own VPN.
- A VPN app running in Personal carries only personal apps.
- Work apps don't use the personal VPN. Without a VPN of their own, they
  connect directly over Wi-Fi or mobile data.
- Personal's "Block connections without VPN" switch doesn't stop work apps
  either.
- Silo itself has no internet permission and makes no network connections. The
  [firewall's](#firewall) optional helper connects only to your own phone.

To send work apps through a VPN:

1. Clone a VPN app to Work, or install one there.
2. Set it up inside Work. It can use a different provider, server or account
   than your personal VPN.
3. In Silo, open Settings › Security › Work profile security › Always-on VPN.
   Pick that VPN app and turn on "Block connections without VPN". If the VPN
   app stops or crashes, work apps lose network access instead of connecting
   directly. Silo doesn't freeze the always-on VPN app, so the freeze tile and
   Auto freeze can't cut Work's network by accident.

This allows splits like these:

| Personal | Work |
| --- | --- |
| VPN A | VPN B, with lockdown |
| VPN A | No VPN, work apps connect directly |
| No VPN | VPN, with lockdown, so only work apps use it |
| VPN A | VPN A, the same app set up in each profile |

One VPN app can't carry traffic for both profiles. To cover both, run a VPN app
in each. If your VPN app can export its configuration, move the file to Work
with File Shuttle or the file picker, then delete the exported copy: it holds
your keys. With a different server in each profile, personal and work apps
don't share an IP address.

Things to know:

- Private DNS (Settings › Network) applies to the whole device, including
  Work, unless a profile's VPN sets its own DNS.
- A VPN app's split tunneling only applies inside the profile it runs in.
- When you pause Work, its VPN stops with it. Work apps don't run then either.

## Backups

Silo exports its settings, Work profile security, the list of work apps and
their Auto freeze and notification choices to a file. Export encrypts the file
with your password by default, using Argon2id and AES-256-GCM. You can export
without encryption after a warning.

Automatic backups write an encrypted backup to a folder you pick a few seconds
after you change a setting. They need a password and keep the number of
versions you choose. Silo stores the password encrypted with a key that stays
on the device. Silo can't recover a lost password.

Silo blocks screenshots of backup password dialogs. Before you import a backup,
Silo shows what it contains and what would change. You choose which settings can
expand sharing between profiles, change the always-on VPN or turn off protection
in Work. Strict isolation keeps its sharing restrictions in place during import.
Silo offers to clone missing work apps and doesn't install or remove apps
without asking. Android's own app backup stays off for Silo.

## Device owner mode

Silo doesn't make itself the device owner. If you set it up as device owner
with Android's tools, Silo opens a Device management screen instead of the
profile lists.

- USB file transfer: restrict file transfer over USB across the device, and
  remove that restriction later. The restriction covers file transfer, not
  charging or all USB data.
- Freeze apps: freeze and unfreeze apps outside a work profile. A frozen app
  stays frozen after a restart. Silo excludes itself, the active launcher,
  admin apps and their delegates, the always-on VPN app and system apps.

## Build from source

```sh
git clone https://github.com/hawkff/Silo.git
cd Silo
./gradlew :app:assembleDebug
```

You need JDK 17 or newer and the Android SDK. Gradle checks dependencies
against the SHA-256 checksums in `gradle/verification-metadata.xml`. Version
names and codes come from Git, so build from a full clone.

## License

Silo is free software under the [GNU General Public License v3](LICENSE).
