# Local PHP Shell

A local PHP shell for Android that lets you run standalone PHP applications and web interfaces directly on your device without external servers.

> ⚠️ **Security Warning**
> Once storage permission is granted, PHP scripts gain **full access to the device's storage** (reading, modifying, and deleting files). **Never run untrusted or third-party PHP scripts** downloaded from unverified sources.

## Key Features

- **Multi-Worker Built-in PHP Server**: runs an embedded local PHP server in the background (`ShellService`) with configurable parallel worker processes (`PHP_CLI_SERVER_WORKERS`) for concurrent HTTP request handling.
- **Integrated WebView**: opens the local web application in full-screen mode with support for modern JavaScript, GET parameters, and Web APIs.
- **System Text Selection (`LPS`)**: optionally adds an `LPS` action to the Android system text-selection menu to forward selected text directly to your web app via a JavaScript event.
- **"Open with" File Support (`LPS: *.html viewer` and `LPS`)**: once a project root folder is selected, renders standalone `.html` / `.htm` files in a separate isolated window (`HtmlViewerActivity`) without PHP execution or linked local file access, and forwards metadata (`path`, `name`, `size`) of any file opened via the `LPS` option directly to your web app via JavaScript.
- **Application Configuration (`app.ini`)**: configure the project directory, entry script, port, worker count, window title, network access, logging, and text-selection menu integration.
- **Flexible PHP Configuration (`php.ini`)**: automatically creates and applies PHP settings (file upload limits, extensions, error handling, CA certificates).
- **Local Filesystem Integration**: select a root directory for your projects and automatically deploy the starter template (`myapp/app.php`) without overwriting existing files.

## Working Directory Structure

After the first launch and selecting a working directory, the app initializes the following base structure:

```text
<Selected_Root_Folder>/
├── app.ini             # Shell and server startup settings
├── php.ini             # PHP interpreter configuration
├── ip.info             # Current IP addresses (local and LAN), updated once at startup
└── myapp/
    └── app.php         # Starter application script (created if missing)
```

- **`ip.info`** — a utility file containing the device's current IP addresses (local `127.0.0.1` and LAN address). Updated automatically once at server startup so PHP scripts can easily retrieve the active address for connections from other devices.

## Configuring `app.ini`

The `app.ini` file controls the shell startup parameters. You can edit it at any time and restart the application:

```ini
[app]
dir = myapp
entry = app.php
lan = false
port = 8080
workers = 1
title = MyApp
allow_external_links = true
log = false
lps_menu = false
```

- **`dir`** — project folder relative to the selected root directory (default: `myapp`).
- **`entry`** — main entry script of the application (default: `app.php`).
- **`lan`** — local network access (`false` — `127.0.0.1` only, `true` — binds to `0.0.0.0` for access from other devices over Wi-Fi or hotspot).
- **`port`** — local web server port (default: `8080`).
- **`workers`** — number of parallel PHP server worker processes (`1`–`16`, default: `1`). Set to `1` to run in single-process mode.
- **`title`** — application window/notification title.
- **`allow_external_links`** — allow navigating to external links (`true` / `false`).
- **`log`** — enable or disable server logging (`true` / `false`).
- **`lps_menu`** — enable or disable the `LPS` item in the Android system text-selection context menu (`true` / `false`, default: `false`).

## System Integration Events

Once a project root folder is selected:

1. **Selected Text (`lpsProcessText`)**: when `lps_menu = true` is set in `app.ini`, selecting text in any Android app shows the **LPS** option. Tapping it opens or brings the shell window to the foreground and dispatches `lpsProcessText` on `window` with the string in `event.text`:

```javascript
window.addEventListener('lpsProcessText', (event) => {
  console.log('Selected text:', event.text);
});
```

2. **Opening `.html` Files (`LPS: *.html viewer`)**: `.html` / `.htm` files opened via Android's "Open with" menu launch in a separate isolated viewer window (`HtmlViewerActivity`) that streams the file directly from disk without loading it into RAM, with PHP execution and linked local resource requests blocked.

3. **Opening Any File via `LPS` (`lpsOpenFile`)**: selecting **LPS** in Android's "Open with" menu for any file brings the shell window to the foreground and dispatches `lpsOpenFile` on `window` with the resolved file path in `event.path`, file name in `event.name`, and file size in bytes in `event.size`:

```javascript
window.addEventListener('lpsOpenFile', (event) => {
  console.log('File name:', event.name);
  console.log('File path:', event.path);
  console.log('File size (bytes):', event.size);
});
```

## Quick Start

1. **Installation**: download `local-php-shell.apk` from the Releases section and install it on your Android device.
2. **Permissions & Folder Selection**: on first launch, grant storage access permission and select the root folder for your projects.
3. **Launch**: the app automatically creates `app.ini`, `php.ini`, `ip.info`, and `myapp/app.php`, starts the local PHP server, and opens the interface.
4. **Development**: edit `app.php` or place your own PHP/HTML/JS/CSS files and SQLite databases inside the working folder using any text editor.

## Building from Source

The project can be built using standard Android Gradle tools or automatically via GitHub Actions (`.github/workflows/build-apk.yml`):

```bash
./gradlew assembleDebug
```

The compiled APK will be located in `app/build/outputs/apk/debug/`.

## License

This project is freely distributed for personal use and local development.
