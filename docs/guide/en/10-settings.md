# Settings

Tap the gear at the bottom of the chat list to open Settings. Touch and hold it to search right away. The round button beside it opens All features, which ends with shortcuts to common settings. On a phone, open **Interface** and hide the button under **Chats**. You can then open All features from **Capabilities** in Settings. In Web mode, tap the app logo and choose **App settings**.

<!-- nav: commonSettings -->
`Settings` · [Open](dshgo://open/settings)

Settings are grouped into six areas: AI, Capabilities, Appearance, General, Hosts, and Help and about. Rows that open a page show their current state on the right.

## Search

Tap **Search settings** at the top and type a name or everyday phrase in English or Chinese ("dark", "keep alive", "don't ask", "api key"). Renamed settings match their old names too. Tap a result to jump straight to that row; when nothing matches, you can send the question to the AI in a new chat.

With the search field empty, you can remove individual searches or clear the settings search history on this device.

## Top card

The top card shows your DeepSeek account or API key and balance; tap it to open your account ([Open](dshgo://open/account)). The bottom line shows the local engine state and opens its page. If no local runtime is installed, you aren't signed in, and a remote host is active, the card shows that host instead.


## AI

- **Models** ([Open](dshgo://open/models)): manage providers and default models; see [Models and providers](02-models.md).
- **Permissions** ([Open](dshgo://open/permission)): control how chats run commands and edit files; see Permissions below.
- **Personalization** ([Open](dshgo://open/personalization)):
  - **Personal preferences** (local engine only): standing instructions for new chats; clear and save to remove them.
  - **Visual replies** (local engine only): on by default, letting the AI reply with charts (line, bar, scatter, radar, gauge, heatmap, Gantt, funnel, waterfall, box plot, candlestick and more), function plots, comparison cards and tappable options, hand you a small calculator, quiz, timer (it alerts you even with the app in the background) or checklist you can drag and tap that works out results on the spot, or build a small web app you can use right in the chat. Cards fill in while they are written, charts and tables open full screen to zoom, and a long press on a card or chart saves or shares it as a picture or copies its data. Tap **Restart now** after changing it.
    - To drag a plot or drawing board inside a card, ask the AI to add `data-dsh-gesture-owner="math-plot"` or `data-dsh-gesture-owner="canvas"` to the canvas element in the `dsh-app` block. Vertical swipes inside the mini app then go to the app. Start a swipe outside the card to scroll the chat.
  - **Agent presets** ([Open](dshgo://open/agent-presets)): pick the default working preset for new chats, or create, copy and edit presets. Coding presets such as **Standard mode** and **PTC mode** include `bash`, `run_code` and other tools; pure persona presets may carry no tools at all.

## Capabilities

- **Phone control** ([Open](dshgo://open/phone)): see [Phone control](04-phone-control.md).
- **Web search** ([Open](dshgo://open/web-search)): choose search and fetch services separately. Refresh the list after installing a plugin. Set third-party keys in that plugin. Older hosts still show the **New search API** switch. Check the selected service’s billing separately from the chat model.
- **Plugins** ([Open](dshgo://open/plugins)): see [Plugins](08-plugins.md); some plugins add rows below.
- **Images and video** ([Open](dshgo://open/media)): manage the current host's media providers, API keys and default models. Image and video services for the same provider and origin can share one key (consumers are listed in details). Enter the API root URL rather than a full generation endpoint; changing origin or reusing a key across origins asks for confirmation. **Check saved configuration** validates local settings only and does not check keys, balance or model permissions online. If the plugin is missing, tap **Install on this host**; see [Chat](01-chat.md) for usage.

## Appearance

- **Theme** ([Open](dshgo://open/appearance)), **Chat text size** and **Collapse steps when done**: see [Appearance](09-appearance.md).
- **Pets** ([Open](dshgo://open/pets)): status pets and the Workshop; see [Pets](06-pets.md).

## General

- **Interface** ([Open](dshgo://open/interface)):
  - **Simple mode**: at the top of Interface settings to put away features you don't use; see below.
  - **Mode** and home: set **Open on launch** (Work), choose **Native** or **Web** as home, and adjust DSH Web options; see [Web mode](05-web.md).
  - Chat and shortcuts: toggle new-chat **Chat suggestions**, **Send with hardware Enter**, **Table tint**, and configure **Swipe-left shortcuts** (see [Chat](01-chat.md)).
  - On mobile, turn on **Smaller group icons** to shrink the icons for pinned chats, folders and projects in the chat list. Text size and tap targets stay the same.
  - **Button next to Send** lets you pin **Context usage**, a `ui.json` shortcut, or a plugin button for the current host. The button stays hidden until you choose one and whenever its action is unavailable.
  - Under **Composer buttons**, turn on **Move recent plugin buttons to the front** to move the button you tap ahead of the other plugin buttons on this host. The rest keep their order. This option is off by default. You can always press and hold a button to drag it.
  - **Sounds & haptics**: **Haptic feedback**, **UI sounds** and **Launch sound** are on by default. **Haptics while replying** is also on by default unless the app detects only basic vibration support. You can still turn it on manually. **Tap strength** offers Light, Standard (the default) and Strong. Tap the selected level again to try it. The effect varies by device. This setting leaves launch, reply and notification haptics unchanged. Completion, approval prompts, questions and errors each have distinct rhythms and cues. Sounds follow media volume on Android and ringer volume on iPhone, and stay silent on silent or vibrate. Turning off system touch vibration usually turns off app haptics too. **Launch haptics** is on by default. Turn it off to skip vibrations during the default launch animation while keeping other haptics and the launch sound.
- **Language**: **System**, **简体中文** or **English**.
- **Notifications** ([Open](dshgo://open/notifications)): turn on **Allow notifications**, then choose **Turn complete**, **Error or stopped**, **Needs approval**, **Questions for you** and **Show live activity** (progress in the status bar or system island). Remote-host alerts require the app running and connected; sound, banners and lock-screen visibility are managed in system settings.
- **Voice** ([Open](dshgo://open/voice)): choose the **Reading voice** ([Open](dshgo://open/voice-reading), shared by read-aloud and voice calls), speech recognition mode (**Automatic**, **DeepSeek**, **System**, **Voice model** or **Another cloud service**), offline voice model downloads, and voice-call options (**Call background**, **Interrupt by speaking**, **Pause before she answers**, **Spoken answers**, **Speakerphone by default**, **Thinking sound** and **Keep call in background**). On iPhone, voice input uses the system recognizer with no local model downloads or live PCM captions yet; voice-call recognition requires a DeepSeek account, API key or cloud recognizer, and background calls stay on by default.
- **Performance** ([Open](dshgo://open/performance)): choose **Auto**, **Full** or **Light**, adjust glass blur, interface motion, fluid motion and **Motion details** (when animations are on, toggle **Progressive edge blur**, **Thinking text shimmer**, **Text scramble reveal** and **Dynamic toolbar motion** individually), plus **Refresh rate** (Auto / Max / System; hidden on iPhone, where iOS manages pacing).
- **Give the local engine more time to connect** is off by default under **Performance** on Android. For repeated retries on a slow network, enable it and restart the local engine. During automatic IPv4 / IPv6 address selection, the engine waits up to 2 seconds before trying the next address. Unresponsive IPv6 may delay fallback to IPv4. Turn it off and restart to restore the default.
  - On Android, **Keep screen on during a task** is off by default. Turn it on to prevent automatic sleep while viewing a running task in native work chat or a live background display preview in the app. Leaving the view, switching apps or finishing the task restores the system timeout. Manually locking the phone can still interrupt a task.
- **Background running** ([Open](dshgo://open/background)): see [Troubleshooting](11-faq.md). Shows when setup is still needed.
  - On Android, **Hide from Recents** removes the entire task card. Reopen the app from its icon or a notification. This is off by default. It keeps ongoing notifications and does not prevent the system from stopping the app.
- **System permissions** ([Open](dshgo://open/system-permissions)): review the system permissions each feature uses.
- **Privacy and sharing** ([Open](dshgo://open/privacy)):
  - **My shared links** ([Open](dshgo://open/shared-links)): see [Sharing and replay](07-sharing.md).
  - **Share configuration**: select the current host's settings, plugins, Workshop items, skills and personal preferences to share as a link, QR code or file (installed Workshop items on this phone can also be shared as a setup even when no host is connected).
  - **Import settings**: choose a `.dshgo` file from **Share configuration**. Check the target host and each proposed change, then select the items you want to import.
  - **Back up and restore app settings** exports theme mode, chat text size, assistant avatar size, reply style, input and display preferences to JSON. If you include SSH addresses, the file also contains host names, addresses, ports and usernames in plain text. Keep it private. Review the addresses before restoring. Existing hosts keep their settings. On a new device, verify each host and re-enter credentials and custom commands. Save the file outside the app before uninstalling. The backup excludes chats, wallpapers, keys, permissions and host trust records.
  - **Hide preview in Recents** hides the thumbnail when switching apps on Android 13 or later. You can still take screenshots in the app.
  - **Send anonymous usage stats** ([Open](dshgo://open/usage-stats)): on by default, off anytime; see [Troubleshooting](11-faq.md).
  - **Upload chat logs to DeepSeek**: shown when the current host provides it.

## Simple mode

<!-- nav: commonSettings,hubSettingsInterface,slimTitle -->
`Settings › Interface › Simple mode` · [Open](dshgo://open/slim-mode)

Put away what you won't use: **Pet** and **Community**. Turn one off and it leaves the drawer, Mode, Settings, All features and the tips; in a settings search, Pet and Community settings that are put away are marked **Put away in Simple mode**, and tapping one brings you back here. Its data stays, and it comes back when you turn it on.

- On first launch, after you pick **This phone** or **Remote host**, the app asks once: **Keep it simple?** **Everything** changes nothing; **Simple mode** goes on to **What won't you use?**, then **Put these away**.

## Hosts

- **Local engine** ([Open](dshgo://open/engine)) and **Remote host** ([Open](dshgo://open/remote)): see [Engine and remote hosts](03-engine-hosts.md).
- **Engine parameters** ([Open](dshgo://open/engine-settings)): **Runtime** (**Subagent**, **Agent loop**, **Command execution**) and **Plugins** (**Plugin inventory** and plugin-specific settings).

## Help and about

- **Help**: starts a new chat asking what the app can do so the AI answers from this guide (hidden in Web mode).
- **Community** ([Open](dshgo://open/community)): user groups and the forum.
- **Diagnostics** ([Open](dshgo://open/diagnostics)): inspect the environment, export a diagnostics bundle, **Let the AI read diagnostics**, or turn on **Automatic failure analysis** (off by default); see [Troubleshooting](11-faq.md).
  - On Android, **App storage** shows app size, app data and the cache included in that data. Tap **Refresh** for a new reading or **Open app info** to manage the cache in system settings.
- **About DSH Go** ([Open](dshgo://open/about)):
  - **Version**: current version and build number in parentheses, e.g. `1.8.1 (10251234)`. Shows **Update available** on the Settings hub when a release is ready.
  - **Check for updates**:
    - When an installer is available, use **Open release page** or **Copy installer link** at the top right of the update sheet. The link points to the full installer for your device even if the app can use a smaller patch.
    - Android: inspect **What’s new**, tap **Update now**, then **Install** once verified (first install requires allowing app installs), or **Skip this version**. The app closes to install while keeping chats and settings. Normal layered engine updates replace only app-managed runtime components and preserve existing apt / npm / pip tools and workspaces; only a full base-system replacement requires reinstalling software outside `/root` (see [Engine and remote hosts](03-engine-hosts.md)). Builds with a different signature (such as test packages) cannot update in place and require uninstalling first, which erases chats, local runtime and settings.
    - **Installation route** on Android uses system confirmation by default. Other routes also require explicit authorization and only accept updates for this app with a matching signature and higher build number. A failed install never switches routes automatically. **Save the package** copies the verified file to Downloads/DSH-Go without changing its signature.
    - If the system flags a risk, pause installation and check the source and version. For official GitHub packages with a published checksum, use **Copy APK details** after download, while waiting for install permission or if an update fails, is cancelled or has no confirmed result. The copy includes the version, APK filename, published SHA-256, download link and size in bytes when available. These details refer to the full APK even for a delta update. A matching checksum only confirms that the file matches the release.
    - iOS: no in-app APK self-update; install new releases through your iOS distribution channel.
  - **Update download source** on Android lets you choose automatic routing, official sources only, a preset or a custom GitHub proxy. Enter an HTTPS prefix such as `https://proxy.example/github/` and tap **Done** to save it. APKs, patches and checksum files try your chosen proxy first, then official sources. Official release information takes precedence. A download already in progress keeps its original settings.
  - **Check automatically**: on by default, checking on launch or resume at most once per 24 hours after a successful check; skipped versions aren't offered again and nothing installs automatically.
  - **Star DSH Go on GitHub** opens the repository. **Open-source licenses** lists third-party components. **Project license and assets** opens the licensing notes in the repository. **Project contributors** opens the contribution history on GitHub.

## Permissions

<!-- nav: commonSettings,featuresPermissions -->
`Settings › Permissions` · [Open](dshgo://open/permission)

- **Current chat**: shown when a chat is open; changes that chat only.
- **Default for new chats**: **Read only**, **Workspace write** or **Full access**. Selecting **Full access** asks **Turn on Full access?** first; on the local engine, native new chats and automations run commands and edit files without asking (remote hosts, Web mode, Safe mode and existing chats aren't affected). Switching back leaves already-created chats unchanged.
- **Access phone files** (local engine only): grants storage access so phone files appear under `/sdcard` in Linux for the AI to read and write. Toggling restarts a running engine and interrupts active replies.
- **Phone control confirmation**: opens **Confirmation** on the Phone control page; see [Phone control](04-phone-control.md).
