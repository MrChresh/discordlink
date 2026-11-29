# DiscordLink

A **server-side only** Fabric mod for Minecraft 1.20.1 that bridges a Minecraft server with one Discord
channel.

Out of the box it forwards

- player chat,
- join / leave messages,
- death messages,
- advancement announcements,
- and anything else the server prints into chat (`/say`, server announcements, ...)

to a Discord **webhook**, so the messages show up with the player's name and head as the author.
Messages posted in the paired Discord channel are echoed back into in-game chat, and Discord users on an
allow-list can run server console commands straight from Discord.

The mod runs on **Java 17** and does not install anything on the client. JDA 5 is bundled inside the jar
(jar-in-jar), so you do not have to add any library to your server.

## Requirements

- Minecraft 1.20.1 with Fabric Loader 0.15 or newer
- [Fabric API](https://modrinth.com/mod/fabric-api) — used for the chat, lifecycle and command events
- Java 17 or newer on the server
- A Discord bot application

## Building

```
gradlew.bat build
```

Building requires a recent JDK (Loom needs it); the produced jar targets Java 17 and runs on Java 17.
The output is `build/libs/discordlink-<version>.jar` — drop it into your server's `mods` folder together
with Fabric API.

## Setting up the Discord bot

1. Open the [Discord developer portal](https://discord.com/developers/applications), create an application and
   add a bot to it.
2. Under **Bot → Privileged Gateway Intents**, enable **Message Content Intent**. Without it the mod receives
   messages but their text is always empty.
3. Copy the **bot token** into `botToken` in the config.
4. Invite the bot to your server with *View Channel* and *Send Messages*
   (`OAuth2 → URL Generator → scope bot`, permissions `View Channel`, `Send Messages`, `Manage Webhooks`).
5. Get the channel id: enable *Developer Mode* in Discord's settings, right-click the channel and choose
   *Copy ID*. Put it into `channelId`.
6. Optional but recommended — create a webhook: **Channel settings → Integrations → Webhooks → New Webhook**,
   copy the URL into `webhookUrl`. When `webhookUrl` is empty the mod sends messages as the bot itself
   instead, so every line shows the bot's name.

## Configuration

The config file is created automatically on the first start at `config/discordlink.json`:

```json
{
  "botToken": "",
  "webhookUrl": "",
  "channelId": "",
  "allowedUserIds": [],
  "forwardChat": true,
  "forwardJoinLeave": true,
  "forwardDeaths": true,
  "forwardAdvancements": true,
  "forwardOtherGameMessages": true,
  "echoDiscordChat": true,
  "usePlayerNames": true,
  "usePlayerAvatars": true,
  "avatarApi": "https://mc-heads.net/avatar/{player}/{size}",
  "showCommandOutput": true,
  "commandPrefix": "!",
  "maxMessageLength": 1800
}
```

| Key | Meaning |
| --- | --- |
| `botToken` | Discord bot token. The bridge stays off while this or `channelId` is empty. |
| `webhookUrl` | Webhook used as the outbound author. Optional; falls back to sending as the bot. |
| `channelId` | The single channel that is bridged in both directions. |
| `allowedUserIds` | Discord **user ids** allowed to run console commands. |
| `forwardChat` | Player chat and player command output. |
| `forwardJoinLeave` | Joins and leaves. |
| `forwardDeaths` | Death messages. |
| `forwardAdvancements` | Advancement announcements. |
| `forwardOtherGameMessages` | Everything else that appears in chat. |
| `echoDiscordChat` | Print Discord messages in game as `[Discord] <name> message`. |
| `usePlayerNames` | Use the player name as the webhook author. |
| `usePlayerAvatars` | Use the player's skin head as the webhook avatar. Needs a webhook. |
| `avatarApi` | Skin api used for the head. `{player}` is the url-encoded name, `{size}` the pixel size. |
| `showCommandOutput` | Reply in Discord with the output of commands run from Discord. |
| `commandPrefix` | Prefix that turns a Discord message into a console command. |
| `maxMessageLength` | Long messages are split at this length (clamped to 100–2000). |

### Getting a Discord user id

Right-click a user → *Copy User ID* (needs *Developer Mode* enabled under *Settings → Advanced*). Add it to
the array as a string:

```json
"allowedUserIds": ["123456789012345678", "987654321098765432"]
```

Only those users may run commands, and only when their message in the bridged channel starts with
`commandPrefix`. Everything else in that channel is treated as chat.

## Commands

In game — everything except `status` needs op permission level 2:

```
/discordlink status              connection state and effective configuration
/discordlink test                send a test message to Discord
/discordlink reload              reread the config and reconnect
/discordlink cmd <command>       run a server console command, output goes to Discord
```

From Discord, prefix a message in the bridged channel with `commandPrefix`:

```
!tp SomePlayer
!gamemode creative SomePlayer
!say hello from discord
```

The leading `/` is optional and the command runs with full console permissions. The reply is posted back into
the channel as a code block.

## Notes

- All Minecraft access happens on the server thread; Discord traffic runs on its own thread, so a slow Discord
  connection never stalls the server.
- `@everyone`, role and user pings from Discord are not rendered as in-game pings, and Minecraft-side mentions
  are not pinged in Discord.
- Avatars are rendered by a public skin api (`mc-heads.net` by default, `minotar.net` works as well) and only
  apply when a `webhookUrl` is configured — messages sent as the bot itself always show the bot's avatar.
  Set `usePlayerAvatars` to `false` to turn them off, or point `avatarApi` at a service you prefer.
## License

CC0-1.0 — see [LICENSE](LICENSE).
