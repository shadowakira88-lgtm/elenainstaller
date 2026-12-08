# Elena Installer

Android app that lists every Elena app, shows the installed version next to the latest GitHub release,
and gives an **Install / Update / Open** button for each one. The installer updates itself the same way.

## Download

Latest APK: https://github.com/shadowakira88-lgtm/elenainstaller/releases/latest/download/ElenaInstaller.apk

## How it works

- The list of apps is `app/src/main/assets/apps.json`. The app reads it from this repo on GitHub every time
  you tap Refresh, so **adding a new app = edit that file and commit** (no new installer build needed).
- Latest version comes from the newest GitHub Release of each repo; installed version comes from the phone.
  The last number of the version (the GitHub run number) is compared.
- Update downloads `<asset>` from the latest release and installs it with the system installer.
- The installer is always in the list as the first row, and a banner appears on top when it has an update.

## Add a new app

Add an entry to `app/src/main/assets/apps.json`:

```json
{ "name": "MyApp", "pkg": "com.example.myapp", "repo": "shadowakira88-lgtm/myapp", "asset": "MyApp.apk", "desc": "What it does" }
```

Optional `windows` block (`{"asset": "...exe", "tagPrefix": "win-", "match": "Name shown by Windows"}`) marks an app that has a
Windows build. Shadow Explorer reads this same file to decide which apps it may install on a paired Windows PC.

Each app repo must publish its APK as a file in a GitHub Release (as the other Elena apps do), and the APK
must be signed with the same key on every build, otherwise Android refuses to update it.
