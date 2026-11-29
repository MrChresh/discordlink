package com.chresh.discordlink;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * JSON configuration stored in <code>config/discordlink.json</code>.
 */
public final class DiscordlinkConfig {
	public static final String FILE_NAME = "discordlink.json";
	/** Default skin api used to render player heads. */
	public static final String DEFAULT_AVATAR_API = "https://mc-heads.net/avatar/{player}/{size}";
	/** Discord renders webhook avatars small, so a modest size is enough. */
	private static final int AVATAR_SIZE = 128;

	/** Discord bot token, used for the incoming (Discord -> Minecraft) direction. */
	public String botToken = "";
	/**
	 * Webhook URL of the channel to write to. Optional: when empty, messages are sent
	 * as the bot itself, which means the bot needs write access to {@link #channelId}.
	 */
	public String webhookUrl = "";
	/** Channel id that is bridged in both directions. */
	public String channelId = "";
	/** Discord user ids that may run server console commands. */
	public List<String> allowedUserIds = new ArrayList<>();

	/** Forward player chat messages to Discord. */
	public boolean forwardChat = true;
	/** Forward join / leave messages to Discord. */
	public boolean forwardJoinLeave = true;
	/** Forward death messages to Discord. */
	public boolean forwardDeaths = true;
	/** Forward advancement announcements to Discord. */
	public boolean forwardAdvancements = true;
	/** Forward everything else the server prints into chat (server announcements, /say ...). */
	public boolean forwardOtherGameMessages = true;
	/** Echo Discord messages into in-game chat. */
	public boolean echoDiscordChat = true;
	/** Use the in-game player name (and head) as the Discord webhook author. */
	public boolean usePlayerNames = true;
	/** Use the player's skin head as the Discord webhook avatar. Requires a webhook. */
	public boolean usePlayerAvatars = true;
	/**
	 * Skin api used to render the avatar. {player} is replaced with the (url encoded) player name and
		 * {size} with the requested size. Works with mc-heads.net, minotar.net and similar services.
	 */
	public String avatarApi = "https://mc-heads.net/avatar/{player}/{size}";
	/** Reply in Discord with the output of commands that were run from Discord. */
	public boolean showCommandOutput = true;
	/** Prefix that marks a Discord message as a server console command. */
	public String commandPrefix = "!";
	/** Messages longer than this are split into multiple Discord messages (max 2000). */
	public int maxMessageLength = 1800;

	public static DiscordlinkConfig load(Discordlink mod) {
		Path path = path();
		Gson gson = new GsonBuilder().setPrettyPrinting().create();

		if (!Files.exists(path)) {
			DiscordlinkConfig config = new DiscordlinkConfig();
			config.save(mod);
			mod.getLogger().info("Created default config at {}", path);
			return config;
		}

		try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
			DiscordlinkConfig config = gson.fromJson(reader, DiscordlinkConfig.class);
			return config != null ? config.sanitized() : new DiscordlinkConfig();
		} catch (IOException | RuntimeException e) {
			mod.getLogger().error("Could not read {}, using defaults", path, e);
			return new DiscordlinkConfig();
		}
	}

	public void save(Discordlink mod) {
		Path path = path();
		try {
			Files.createDirectories(path.getParent());
			try (Writer writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
				new GsonBuilder().setPrettyPrinting().create().toJson(this, writer);
			}
		} catch (IOException e) {
			mod.getLogger().error("Could not write {}", path, e);
		}
	}

	public boolean isConfigured() {
		return !botToken.isBlank() && !channelId.isBlank();
	}

	public boolean isAllowed(long discordUserId) {
		String id = Long.toString(discordUserId);
		for (String allowed : allowedUserIds) {
			if (allowed.trim().equals(id)) {
				return true;
			}
		}
		return false;
	}

	public int messageLimit() {
		return Math.min(2000, Math.max(100, maxMessageLength));
	}

	/**
	 * Builds the avatar url of a player through the configured skin api, or null when the
	 * avatars are disabled or the api is not usable.
	 */
	public String avatarUrl(String playerName) {
		if (!usePlayerAvatars || avatarApi == null || avatarApi.isBlank()) {
			return null;
		}
		if (playerName == null || playerName.isBlank()) {
			return null;
		}

		String encoded = URLEncoder.encode(playerName.trim(), StandardCharsets.UTF_8).replace("+", "%20");
		String url = avatarApi.replace("{player}", encoded).replace("{size}", Integer.toString(AVATAR_SIZE));
		return url.startsWith("https://") || url.startsWith("http://") ? url : null;
	}

	private DiscordlinkConfig sanitized() {
		if (botToken == null) {
			botToken = "";
		}
		if (webhookUrl == null) {
			webhookUrl = "";
		}
		if (channelId == null) {
			channelId = "";
		}
		if (allowedUserIds == null) {
			allowedUserIds = new ArrayList<>();
		}
		if (commandPrefix == null || commandPrefix.isBlank()) {
			commandPrefix = "!";
		}
		if (avatarApi == null || avatarApi.isBlank()) {
			avatarApi = DEFAULT_AVATAR_API;
		}
		return this;
	}

	public static Path path() {
		return FabricLoader.getInstance().getConfigDir().resolve(FILE_NAME);
	}
}
