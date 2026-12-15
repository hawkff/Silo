# Changelog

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
