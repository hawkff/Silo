# Changelog

## 0.0.7

- Turn on Liquid glass in More options > Appearance for frosted bars on
  Android 12 and later. Android 13 adds a lens around the profile switcher.
  Battery saver and disabled animations turn off blur.
- The profile indicator follows your swipe between Personal and Work. At
  large text sizes, the labels move below the icons. The indicator adapts
  to high-contrast Material You colors to keep both labels readable.
- App names stand out from package IDs. The toolbar and profile tabs have
  new outline icons. Look for the snowflake to freeze marked apps.
- Silo skips background capture when the bars are opaque and updates app
  icons individually as they load.

## 0.0.6

- Firewall for Work apps, on Android 13 and later. Keep an app off Wi-Fi and
  mobile data without using the VPN slot. Set it up in More options > Firewall,
  then turn off Allow network access in the app's actions. Silo installs a small
  helper app for it, since Silo itself has no internet permission.
- When you install an app in Work, choose whether it gets network access. Without
  it, the app stays frozen until the firewall blocks it.
- Android forgets the firewall when the phone restarts. Silo keeps blocked apps
  frozen until you tap Turn on firewall in its notification.
- Backups include the list of blocked apps.
- Updated Haze, AndroidX Activity, Core and Fragment.

## 0.0.5

- **Important on Android 14 to 16:** a phone that lost power within about 10
  seconds after Silo unfroze an app could fail to start. Silo now has Android
  save the change at once.
- Touch and hold an app to select several. In Work, freeze, unfreeze or mark
  the selected apps with Auto freeze. In Personal, clone them to Work.
- Make a separate copy, in an app's actions, installs a second app from it in
  the same profile, with its own accounts and data. You can make up to 36.
  Some apps, such as banking apps and games, don't work as copies. App stores
  don't update copies, so Silo has Update this copy for that.
- Install split APKs into Work from an .apks, .xapk or .apkm file. Silo
  doesn't install extra data files (OBB) that some .xapk files contain.
- Backups include Work profile security: restrictions, links, calendar access,
  always-on VPN, the permission policy and the permission watcher. An import
  loosens protection only where you check it.
- Keep frozen after restart, in a work app's actions, freezes that app before
  you first unlock the phone after a restart. Use it with a firewall that loses
  its rules then, such as ShizuWall. Silo can't see whether the firewall is on.
- File Shuttle can rename files and folders. A new file whose name is taken
  gets a number instead of failing.
- File Shuttle lists folders of any size and reports missing access at once.
- App lists sort names without regard to letter case.
- The Auto freeze delay no longer changes when the phone's clock does.

## 0.0.4

- Strict isolation starts off. Turn it on in Work profile security to pause
  sharing between profiles, block work screenshots and copying out of Work,
  and deny new runtime permission requests. Turn it off to restore your
  previous settings. You may need to add widgets again or reconnect apps.
- On Android 9 and later, open a work app's Permissions screen to block
  metered data without root or a VPN. Unmetered Wi-Fi still works.
- Settings › About › Check latest release opens GitHub in your browser.
  Silo still has no internet permission.
- Cross-profile services accept calls only from Silo in the same profile or
  its paired profile. Silo rejects web addresses with a username or password
  before sharing them. APK transfers require the original read-only link.
- Silo blocks screenshots of backup password dialogs, clears temporary
  import data and rejects backups with conflicting encryption settings.
- The permission watcher skips unchanged writes and retries failed saves.

## 0.0.3

- On Android 11 and later, Show all apps includes system services without
  launcher icons. Search by name or package ID in either profile. In Work,
  you can freeze and unfreeze these services where Android allows it.
- Each tab shows only apps installed in that profile. Silo makes fewer calls
  to Android to load the default list and sends less data between profiles.
- Silo requests `QUERY_ALL_PACKAGES` to find these services. It still has no
  internet permission.
- On the first scan after updating, the permission watcher skips alerts for
  existing grants on previously untracked system packages without a MAIN
  activity. It keeps pending alerts for user-installed apps.

## 0.0.2

- Automatic backups now scan the folder in one query and skip opening old
  files when all backups fit within the limit you set.
- Silo keeps old backups if the storage provider returns an incomplete list,
  lists the same file twice or shows a newer backup during cleanup.
- Silo checks each file name again before deletion and keeps backups you
  renamed during cleanup.

## 0.0.1

First release. Silo adds these features to what Shelter does:

- Turn on Freeze notification on launch for a work app. When you open that
  app through Silo, a notification with a Freeze app button appears.
- A Quick Settings tile freezes all apps marked with Auto freeze.
- Work profile security settings block screenshots of work apps, copying text
  out of Work, debugging and unknown sources. Silo tells you when Android
  didn't apply a change.
- A default permission policy sets new permission requests from work apps to
  Ask or Deny. The permission watcher notifies you when a work app gains a
  runtime permission and offers a Deny button.
- You can set an always-on VPN app for Work and block work connections
  without VPN.
- Web links can open across profiles in both directions. Both switches start
  off, and Silo shows the full address before it opens a link.
- The work calendar allowlist picks which personal apps can read work
  calendar events, on Android 10 and later.
- File and photo pickers can reach the other profile's files without File
  Shuttle. This setting starts off.
- Settings export encrypts the file with your password by default. Automatic
  backups write encrypted copies to a folder you pick. Import shows what a
  backup changes before Silo applies it.
- As device owner, Silo freezes apps outside a work profile and restricts USB
  file transfer for the whole device.
- Appearance settings offer themes, color palettes and a glass style for the
  bars. You can also pick the launcher icon.
- Silo targets Android 17.
