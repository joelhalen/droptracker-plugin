# DropTracker

Get a drop, and your clan's Discord knows about it a few seconds later, screenshot included.

DropTracker keeps track of your loot, personal bests, collection log and more while you play. It posts the good stuff to your clan's Discord, ranks you on the leaderboards, and scores your clan's bingos and competitions for you. There are no forms to fill in and no screenshots to paste.

It's free, and you don't need a clan to use it.

[Website](https://www.droptracker.io/) · [Discord](https://discord.gg/droptracker) · [Docs](https://www.droptracker.io/docs)

![A collection log slot posted to a clan's Discord, with the screenshot the plugin took](https://raw.githubusercontent.com/joelhalen/droptracker-plugin/master/.github/readme/discord-post.png)

## What it tracks

- **Loot** from monsters, bosses, raids, clues, player kills and other activities
- **Collection log** slots
- **Personal bests**, raids included
- **Combat achievements**
- **Pets**
- **Levels** and XP milestones past 99
- **Quests** and **achievement diaries**
- **Slayer tasks**
- **Deaths**

Each one has its own switch, so you can turn off anything you'd rather keep to yourself.

## For you

- **A profile page** with your drops, personal bests, collection log and progress. [See the leaderboards](https://www.droptracker.io/leaderboards) to find out where you'd rank.
- **A side panel in RuneLite** where you can look up players and clans, check what you've submitted, and follow your events.
- **Events on your screen**: your team's task, progress and standing, with a pop-up when something is completed.
- **Clips of your best moments.** The Recorder saves a short 3D replay of a drop, a pet or a personal best, and you can watch it back on the website from any angle or download it as a video. It's off until you turn on **Capture video clips** under **Screenshots**. Pick which moments to keep in the side panel's **Recorder** tab, or set a hotkey for everything else.

## For your clan

Every clan gets a loot leaderboard that updates itself, right in Discord:

![A clan lootboard showing the month's top looters and most valuable drops](https://www.droptracker.io/img/clans/2/lb/lootboard.png)

**Run events without a spreadsheet.** Set up a bingo, a board game or a boss or skill of the week, and tiles fill in as your members play.

![A bingo board with three teams, showing who contributed to a tile](https://raw.githubusercontent.com/joelhalen/droptracker-plugin/master/.github/readme/bingo-board.png)

There's plenty more once your clan is set up:

- **Clan chat in Discord**, and Discord messages back in your clan chat
- **Points** for drops, achievements, and even time spent in voice chat, with a leaderboard in Discord
- **Hall of Fame** with your clan's fastest kills
- **Clan Log**: a collection log your whole clan fills together ([here's one](https://www.droptracker.io/groups/pegasus-pvm/log))
- **Clan bank** that follows your coffer, donations and event prizes
- **Discord roles** kept up to date for your members
- **Monthly recaps** and a yearly **Wrapped**
- **Audit logs**, so you can see who changed what

![The clan bank page, with the balance, donations and payouts](https://raw.githubusercontent.com/joelhalen/droptracker-plugin/master/.github/readme/clan-bank.png)

## Getting started

1. Install **DropTracker** from the Plugin Hub.
2. Open its settings and, under **Advanced**, turn on **Use API**. RuneLite will warn you that it connects to our server. This is what makes the side panel, events and lookups work.
3. In the game's own settings, turn on **Collection log - New addition notification**, with the pop-up. Without it, we can't see new log slots.
4. Go get a drop!
5. Sign in at [droptracker.io](https://www.droptracker.io/) and [claim your account](https://www.droptracker.io/docs/link-account), so your profile is yours to manage.

**Setting up a clan?** Follow [this guide](https://www.droptracker.io/docs/create-group). It takes a few minutes, and you'll need a [Wise Old Man](https://wiseoldman.net/) group, since that's where we get your member list.

## What gets sent

The plugin sends us things about your account, so here's what to expect:

- **Each thing you track** arrives with your account name and the details of what happened. Drops also list the players near you, which is how a raid split gets shared out fairly. Personal bests include the gear you used, and deaths include where you died and what you had on you. Player kills include who you killed and where.
- **Screenshots** are taken for drops worth 250k or more, level-ups from 75, and your other achievements. Change those limits or turn screenshots off under **Screenshots**.
- **Privacy mode** keeps private messages, what you're typing, or the whole chatbox out of screenshots. It's off until you set it.
- **Clips** are only recorded if you turn them on. A clip holds what the game showed around you: your screen, camera, mouse and game sounds, and the names and gear of players near you. What people say and what you type are never in it. Only you can watch your clips on the website, with other players' names left out (our site admins can open one to fix a problem or handle abuse). If your clan adds videos to its Discord posts, those do show names.
- **Clan chat** is only sent if your clan has set up the bridge to Discord. **Clan chat sync** turns it off for you.
- **Your levels and the plugin's own settings** are sent when you log in, so your profile stays current and we can help when something breaks.
- **With Use API on**, your profile also gets your quests, diaries, combat achievements and collection log, and what your character looks like. Both have a switch under **Advanced**.
- **With Use API off**, the plugin doesn't connect to our server, but what you track still reaches us through Discord webhooks.

We never send your bank. The [privacy policy](https://www.droptracker.io/privacy) has the complete list, and you can [have your data removed](https://www.droptracker.io/docs/data-removal) whenever you like.

## Something not working?

- **Collection log slots are missing:** check the game setting from step 3.
- **Nothing shows up at all:** make sure that kind of submission is on under **Tracking**, then look at the **Activity** tab in the side panel. It shows what was sent and lets you retry anything that failed.
- **Drops show on the site but not in your clan's Discord:** you may not be in your clan's Wise Old Man group yet, or the drop was below the value your clan posts.

Still stuck, or have an idea? Come and talk to us [on Discord](https://discord.gg/droptracker). You can also [suggest a feature](https://www.droptracker.io/suggestions), and we do read them.

## License

BSD 2-Clause, see [`LICENSE`](LICENSE).

### Third-party code

Portions of this plugin are adapted from other open-source RuneLite projects,
all BSD 2-Clause. Their copyright holders are listed in [`LICENSE`](LICENSE),
and the adapted files carry a notice pointing back to their source:

| Source | Used for |
|---|---|
| [HC Kill Cam](https://github.com/Dextiz/hcw-killcam) (SANDR) | The Recorder: reading the scene around the player so it can be replayed in 3D — `ReplayRecorder` |
| [RuneProfile](https://github.com/ReinhardtR/runeprofile-plugin) (Reinhardt Rijna) | Achievement diary counts, and the collection-log read below — `AchievementDiaryArea`, `CollectionLogScraper` |
| [WikiSync](https://github.com/weirdgloop/WikiSync) (andmcadams) | Full collection-log read technique, by way of RuneProfile — `CollectionLogScraper`, `CollectionLogSlots` |
| [RuneLite](https://github.com/runelite/runelite)'s Chat Commands (l2-, Adam) | Reading the adventure log and pet list — `WidgetEventHandler` |
| [TrackScape Connector](https://github.com/fatfingers23/trackscape-connector-plugin) (Bailey Townsend) | Clan broadcast/chat relay and the Discord→game chat bridge — `ClanRelayService`, `ChatMessageUtil` |
| [Dink](https://github.com/pajlads/DinkPlugin) (pajlads, Jake Barter) | Chat/popup watcher patterns used across the event handlers |

The page that plays clips back on our website builds on more projects. They're
listed there under **Credits**.
