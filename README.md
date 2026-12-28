# [The DropTracker](https://www.droptracker.io/)

Track your drops, compete in leaderboards, and share achievements with your clan.

- **Website**: [droptracker.io](https://www.droptracker.io/)
- **Discord**: [Join the DropTracker Discord](https://discord.gg/droptracker)
- **Docs/Wiki** (WIP): [droptracker.io/wiki](https://www.droptracker.io/wiki)

![image](https://www.droptracker.io/img/clans/2/lb/lootboard.png)

---
![image](https://i.imgur.com/4AcNxp8.png)


## What we offer
### RuneLite plugin:
  **Tracked events:**
  - **Sync clan chat with Discord**
  - **Loot** (non-PvP sources)
  - **Collection log** slot unlocks
  - **Combat achievements**
  - **Personal bests** (PBs)
  - **Quest completions**
  - **Pets**
  - **Experience / level-ups**
  - **Deaths**
  - **Slayer Tasks**
  - **Achievement Diaries**

![image](https://i.imgur.com/UIEN02S.png)

### Discord Bot / Website
  **Features**:
  - **Automatic** event management
  - **Sync Discord roles** to your clan members
  - **Clan Coffer** tracking + a dedicated **Clan Bank**
  - **Monthly Recaps** + **Annual Wrapped**
  - **Hall of Fame** - a leaderboard of your group's best-ranking personal bests
  - **Audit Logs** - see who changed what in your group + event(s), and when.
  - **Clan Log** - track what items your clan has ever received towards a shared [Clan Log](https://www.droptracker.io/groups/pegasus-pvm/log)
  - **Configurable Points** - award points to your members
    - **Engagement rewards**: Award members for time spent in voice chat with others, and for general discord activity
    - **Achievements**: Automatically award points based on achievements + drops your players receive, even optionally splitting them amongst participating members.
    - **View Leaderboards**: Send an always-up-to-date message with a points leaderboard to your Discord, or view it any time on our site.
<img width="1133" height="943" alt="image" src="https://github.com/user-attachments/assets/d0af9b55-3c56-4375-9012-c172159d2b22" />


---

## Installation

### From RuneLite Plugin Hub

Search for **DropTracker** in the RuneLite Plugin Hub and install it.

## Getting started (recommended path)

### 1) Decide whether you want API features

Many enhanced features require API connectivity (e.g., group config rules, side panel features).

In RuneLite: **Configuration (wrench icon)** → search **DropTracker** → **API Configuration**:
- Enable **Use API Connections**
- (Optional) keep **Receive in-game messages** enabled for confirmation notices

### 2) Enable the tracking you want

In RuneLite: **DropTracker** config:
- **Loot Tracking** → enable drops, ensure that the screenshot threshold matches your group's, or your preference.
- **PBs / Clogs / CAs / Pets / Quests / XP** → toggle each category and screenshot options according to your liking.

### 3) (Optional) Turn on the Side Panel

The plugin can add a RuneLite side panel for DropTracker-related UI.

- **Side Panel** → enable **Show Side Panel**
- Note: the panel is designed to work primarily with **Use API Connections** enabled.

---

## Proof capture (Screenshots)

Submissions that qualify for proof capture attach a screenshot of your client.

### What actually gets sent

- A single image file (`image.png` or `image.jpeg`, depending on your compression threshold) attached to the submission.

---

## How it works (high-level)

- **Event detection**
  - Drops: triggered by RuneLite loot events
  - Achievements: detected via chat messages and widget events (PBs, CAs, Clogs, quests, etc.)
- **Qualification**
  - Locally: your config toggles decide whether the plugin should send a given event type
  - Via API (when enabled): the plugin fetches group configs and checks per-group rules (minimum value, screenshot-only groups, stacked item rules, etc.)
- **Capture**
  - If the event type/config exceeds your configured requirements for a screen capture, a screenshot is taken
- **Submission**
  - A webhook payload is posted as multipart form-data (Discord-style `payload_json`, regardless of Webhook or API configuration the data is 1:1)
  - If a screenshot was captured, the image file is attached

---

## Configuration guide (what the important toggles mean)

These names match what you’ll see in RuneLite’s config UI.

- **Loot Tracking**
  - **Enable Loot Tracking**: sends loot events
  - **Screenshot Drops** + **Screenshot minimum**: attaches screen capture for drops above the threshold
- **Personal Bests**
  - **Enable PBs**: sends PB events
  - **Screenshot PBs**: attaches screen capture when a PB happens
- **Collection Logs**
  - **Enable Clogs** / **Screenshot Clogs**
  - Note: requires OSRS collection log notification settings (see Troubleshooting)
- **Combat Achievements**
  - **Enable CAs** / **Screenshot CAs**
- **Pet Tracking**
  - **Enable Pets** / **Screenshot Pets**
- **Experience / Level**
  - **Track Experience**: sends XP gains
  - **Enable Levels**: sends level-up events
  - **Screenshot Levels** + **Minimum Level to Screenshot**: screen capture rules for level-ups
- **Quest Tracking**
  - **Track Quests** / **Screenshot Quests**
- **Miscellaneous**
  - **Hide PMs**: hides private chat during proof capture
  - **Image Compression Threshold (KB)**: screenshots under this size are sent as lossless PNG; larger ones are compressed to JPEG
- **API Configuration**
  - **Use API Connections**: enables the DropTracker API integration
  - **Receive in-game messages**: shows confirmations/notices
  - **Debug Logging**: writes extra local debug data to a file

---

## Troubleshooting

### Collection log not detected

OSRS-side settings are required:
- **Settings → Notifications → Collection log**: ON
- Ensure game message/popup settings are enabled as required by your OSRS client configuration

### Events not sending at all

- Confirm the category is enabled (Loot/PBs/CAs/etc.)
- If using API features, ensure **Use API Connections** is enabled
- Check your RuneLite logs folder: **Help → Open Logs Folder**
- Reach out to us in our [Discord server](https://discord.gg/droptracker)

---

## Privacy & security notes

- **Hide PMs (proof capture)**: optional privacy toggle for screenshot capture (may not always hide messages from *prior* to the achievement...)
- **Network**: enabling API features allows outbound connections to DropTracker’s API (see the warning in RuneLite config).

---

## Support

- **Docs/Wiki**: [droptracker.io/wiki](https://www.droptracker.io/wiki)
- **Discord**: [Join the DropTracker Discord](https://discord.gg/droptracker)

---

## License

See [`LICENSE`](LICENSE)

### Third-party code

Portions of this plugin are adapted from other open-source RuneLite projects,
all BSD 2-Clause. Their copyright holders are listed in [`LICENSE`](LICENSE),
and the adapted files carry a notice pointing back to their source:

| Source | Used for |
|---|---|
| [RuneProfile](https://github.com/ReinhardtR/runeprofile-plugin) (Reinhardt Rijna) | glTF export of the player's character model — `io.droptracker.modelexport` |
| [WikiSync](https://github.com/weirdgloop/WikiSync) (andmcadams) | Full collection-log read technique, by way of RuneProfile — `CollectionLogScraper` |
| [RuneLite](https://github.com/runelite/runelite) (Abex) | Jagex HSL colour conversion — `modelexport/JagexColor` |
| [TrackScape Connector](https://github.com/fatfingers23/trackscape-connector-plugin) (Bailey Townsend) | Clan broadcast/chat relay and the Discord→game chat bridge — `ClanRelayService`, `ChatMessageUtil` |
| [Dink](https://github.com/pajlads/DinkPlugin) (pajlads, Jake Barter) | Chat/popup watcher patterns used across the event handlers |
