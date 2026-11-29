package com.chresh.discordlink;

import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Icon;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.Webhook;
import net.dv8tion.jda.api.entities.WebhookClient;
import net.dv8tion.jda.api.entities.WebhookType;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.channel.unions.MessageChannelUnion;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.requests.restaction.WebhookAction;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;

/**
 * Owns the Discord connection: sends messages out through a webhook that the bot creates and
 * reuses in the bridged channel, and forwards messages from that channel back into the game.
 * Without permission to manage webhooks the bot falls back to posting as itself.
 */
public final class DiscordBridge {
	private static final Set<Message.MentionType> NO_MENTIONS = EnumSet.noneOf(Message.MentionType.class);
	/** Name the bridge's own webhook is created with and recognised by. */
	private static final String WEBHOOK_NAME = "Minecraft";
	/** Used as the webhook's default avatar, for messages without a player attached. */
	private static final String MOD_ICON = "/assets/discordlink/icon.png";

	private final Discordlink mod;

	private JDA jda;
	private volatile WebhookClient<Message> webhook;
	private volatile TextChannel channel;
	private volatile String webhookState = "not connected";

	private final LinkedBlockingQueue<Outbound> outbound = new LinkedBlockingQueue<>();
	private Thread senderThread;

	private Consumer<Inbound> onInboundMessage = message -> {
	};
	private Consumer<ConsoleCommand> onConsoleCommand = command -> {
	};

	public DiscordBridge(Discordlink mod) {
		this.mod = mod;
	}

	public void setHandlers(Consumer<Inbound> onInboundMessage, Consumer<ConsoleCommand> onConsoleCommand) {
		this.onInboundMessage = onInboundMessage;
		this.onConsoleCommand = onConsoleCommand;
	}

	/** A message coming from Discord. */
	public record Inbound(String authorName, String avatarUrl, String text) {
	}

	/** A console command requested from Discord, already authorised. */
	public record ConsoleCommand(String command, long userId, String authorName) {
	}

	/** A message that should be written to Discord. */
	private record Outbound(String text, String authorName, String avatarUrl) {
	}

	public synchronized void start(MinecraftServer server) {
		stop();

		DiscordlinkConfig config = mod.config();
		if (!config.isConfigured()) {
			mod.getLogger().info("Not connecting to Discord: set botToken and channelId in {} to enable the bridge.",
					DiscordlinkConfig.FILE_NAME);
			return;
		}

		try {
			JDABuilder builder = JDABuilder.createLight(config.botToken,
					GatewayIntent.GUILD_MESSAGES, GatewayIntent.DIRECT_MESSAGES, GatewayIntent.MESSAGE_CONTENT);

			for (CacheFlag flag : CacheFlag.values()) {
				builder.disableCache(flag);
			}

			builder.addEventListeners(new InboundListener());
			this.jda = builder.build();

			this.senderThread = new Thread(this::drainOutbound, "discordlink-outbound");
			this.senderThread.setDaemon(true);
			this.senderThread.start();

			mod.getLogger().info("Connecting to Discord (channel {})...", config.channelId);
		} catch (RuntimeException e) {
			mod.getLogger().error("Could not start the Discord connection", e);
		}
	}

	public synchronized void stop() {
		Thread thread = this.senderThread;
		this.senderThread = null;
		if (thread != null) {
			thread.interrupt();
		}
		outbound.clear();

		JDA current = this.jda;
		this.jda = null;
		this.webhook = null;
		this.channel = null;
		this.webhookState = "not connected";
		if (current != null) {
			current.shutdown();
			mod.getLogger().info("Disconnected from Discord.");
		}
	}

	public synchronized boolean isConnected() {
		JDA current = this.jda;
		return current != null && current.getStatus() == JDA.Status.CONNECTED;
	}

	/** Queues a plain system message for Discord. Safe to call from the server thread. */
	public void send(String text) {
		enqueue(text, null, null);
	}

	/** Queues a message for Discord, attributed to an in-game player when enabled. */
	public void send(String text, String playerName, String playerAvatarUrl) {
		enqueue(text, playerName, playerAvatarUrl);
	}

	private void enqueue(String text, String playerName, String playerAvatarUrl) {
		String clean = TextUtil.sanitize(text);
		if (clean.isEmpty()) {
			return;
		}

		DiscordlinkConfig config = mod.config();
		String name = config.usePlayerNames && playerName != null ? playerName : null;
		String avatar = playerName != null && config.usePlayerAvatars ? playerAvatarUrl : null;

		for (String part : split(clean, config.messageLimit())) {
			outbound.add(new Outbound(part, name, avatar));
		}
	}

	/**
	 * Sends queued messages one at a time. Discord rate limits webhooks tightly, so outbound
	 * traffic is serialised on its own thread instead of being fired from the server thread.
	 */
	private void drainOutbound() {
		while (!Thread.currentThread().isInterrupted()) {
			Outbound message;
			try {
				message = outbound.take();
			} catch (InterruptedException e) {
				return;
			}

			try {
				deliver(message);
			} catch (RuntimeException e) {
				mod.getLogger().warn("Could not send a message to Discord", e);
			}
		}
	}

	private void deliver(Outbound message) {
		WebhookClient<Message> hook = this.webhook;
		if (hook != null) {
			var action = hook.sendMessage(message.text())
					.setUsername(message.authorName() != null ? message.authorName() : WEBHOOK_NAME)
					.setAllowedMentions(NO_MENTIONS);
			if (message.avatarUrl() != null) {
				action = action.setAvatarUrl(message.avatarUrl());
			}
			action.queue(null, error -> mod.getLogger().warn("Discord webhook send failed: {}", error.toString()));
			return;
		}

		TextChannel target = this.channel;
		if (target == null) {
			return;
		}
		target.sendMessage(message.text()).setAllowedMentions(NO_MENTIONS)
				.queue(null, error -> mod.getLogger().warn("Discord send failed: {}", error.toString()));
	}

	/**
	 * Finds the channel that is bridged. Guilds and their channels are part of the startup
	 * payload, so this works without enabling any additional intent.
	 */
	private TextChannel resolveChannel(JDA api) {
		TextChannel cached = this.channel;
		if (cached != null) {
			return cached;
		}

		try {
			TextChannel found = api.getTextChannelById(mod.config().channelId);
			if (found != null) {
				this.channel = found;
			}
			return found;
		} catch (RuntimeException e) {
			mod.getLogger().debug("Could not resolve channel {}", mod.config().channelId, e);
			return null;
		}
	}

	/**
	 * Reuses the bridge's webhook when it already exists and creates it otherwise, so nothing
	 * has to be set up in Discord by hand.
	 */
	private void prepareWebhook(JDA api, TextChannel target) {
		target.retrieveWebhooks().queue(existing -> {
			for (Webhook hook : existing) {
				if (hook.getType() == WebhookType.INCOMING && WEBHOOK_NAME.equals(hook.getName())) {
					useWebhook(api, hook, "reusing the existing");
					return;
				}
			}
			createWebhook(api, target);
		}, error -> fallBackToBotMessages(target, "could not list the webhooks", error));
	}

	private void createWebhook(JDA api, TextChannel target) {
		WebhookAction action = target.createWebhook(WEBHOOK_NAME);
		Icon icon = modIcon();
		if (icon != null) {
			action = action.setAvatar(icon);
		}

		action.reason("Created by the DiscordLink mod").queue(hook -> useWebhook(api, hook, "created a new"),
				error -> fallBackToBotMessages(target, "could not create a webhook", error));
	}

	private void useWebhook(JDA api, Webhook hook, String description) {
		try {
			this.webhook = WebhookClient.createClient(api, hook.getUrl());
			this.webhookState = "webhook " + hook.getId() + ", managed by the bot";
			mod.getLogger().info("{} webhook {} in #{} - outbound messages are sent through it.",
					description, hook.getId(), hook.getChannel().getName());
		} catch (RuntimeException e) {
			fallBackToBotMessages(hook.getChannel().asTextChannel(), "could not use webhook " + hook.getId(), e);
		}
	}

	private void fallBackToBotMessages(TextChannel target, String what, Throwable error) {
		this.webhook = null;
		this.webhookState = "sending as the bot: " + what;
		mod.getLogger().warn("{} in #{}: {}. Give the bot the 'Manage Webhooks' permission to get per player "
				+ "names and heads, otherwise messages are posted as the bot itself.", what, target.getName(),
				error.toString());
	}

	/** The mod icon, used as the default avatar of the bridge's webhook. */
	private Icon modIcon() {
		try (InputStream icon = DiscordBridge.class.getResourceAsStream(MOD_ICON)) {
			if (icon == null) {
				return null;
			}
			return Icon.from(icon.readAllBytes());
		} catch (IOException | RuntimeException e) {
			mod.getLogger().debug("Could not read the mod icon for the webhook avatar", e);
			return null;
		}
	}

	/** How outbound messages are currently posted, for the status command. */
	public String webhookState() {
		return webhookState;
	}

	private static List<String> split(String text, int limit) {
		List<String> parts = new ArrayList<>();
		int index = 0;
		while (index < text.length()) {
			int end = Math.min(text.length(), index + limit);
			if (end < text.length()) {
				int breakAt = text.lastIndexOf(' ', end);
				if (breakAt > index) {
					end = breakAt;
				}
			}
			parts.add(text.substring(index, end));
			index = end;
		}
		return parts;
	}

	private final class InboundListener extends ListenerAdapter {
		@Override
		public void onReady(ReadyEvent event) {
			JDA api = event.getJDA();
			mod.getLogger().info("Discord connected as {}.", api.getSelfUser().getName());

			TextChannel target = resolveChannel(api);
			if (target == null) {
				webhookState = "channel " + mod.config().channelId + " is not visible to the bot";
				mod.getLogger().warn("The bot cannot read channel {}. Invite the bot to the server and allow it to "
						+ "view that channel.", mod.config().channelId);
				return;
			}
			prepareWebhook(api, target);
		}

		@Override
		public void onMessageReceived(MessageReceivedEvent event) {
			Message message = event.getMessage();
			User author = message.getAuthor();
			if (author.isBot() || author.isSystem() || message.isWebhookMessage()) {
				return;
			}

			DiscordlinkConfig config = mod.config();
			String expectedChannel = config.channelId;
			if (!expectedChannel.isBlank() && !Long.toString(message.getChannelIdLong()).equals(expectedChannel)) {
				return;
			}

			String text = TextUtil.sanitize(message.getContentRaw());
			for (Message.Attachment attachment : message.getAttachments()) {
				String link = attachment.getUrl();
				text = text.isEmpty() ? link : text + " " + link;
			}
			if (text.isEmpty()) {
				return;
			}

			String prefix = config.commandPrefix;
			if (!prefix.isBlank() && text.startsWith(prefix)) {
				String command = TextUtil.sanitize(text.substring(prefix.length()));
				if (command.isEmpty()) {
					return;
				}
				if (!config.isAllowed(author.getIdLong())) {
					acknowledge(event, "You may not run server commands. Your Discord ID is `" + author.getId() + "`.");
				} else {
					onConsoleCommand.accept(new ConsoleCommand(command, author.getIdLong(), author.getEffectiveName()));
				}
				return;
			}

			if (!config.echoDiscordChat) {
				return;
			}

			Inbound inbound = new Inbound(author.getEffectiveName(), author.getEffectiveAvatarUrl(), text);
			MinecraftServer server = mod.server();
			if (server != null) {
				server.executeIfPossible(() -> onInboundMessage.accept(inbound));
			}
		}
	}

	private static void acknowledge(MessageReceivedEvent event, String text) {
		MessageChannelUnion channel = event.getChannel();
		channel.sendMessage(text).setAllowedMentions(NO_MENTIONS).queue(null, error -> {
			// Nothing useful to do when the acknowledgement itself fails.
		});
	}
}
