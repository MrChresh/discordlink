package com.chresh.discordlink;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Bridges the server chat with a Discord channel: game events go out through a webhook,
 * Discord messages come back into chat, and allow-listed users can run console commands.
 */
public final class Discordlink implements ModInitializer {
	public static final String MOD_ID = "discordlink";

	private static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private DiscordlinkConfig config;
	private DiscordBridge bridge;
	private volatile MinecraftServer server;

	@Override
	public void onInitialize() {
		this.config = DiscordlinkConfig.load(this);
		this.bridge = new DiscordBridge(this);

		bridge.setHandlers(this::handleDiscordMessage, this::handleDiscordCommand);

		ServerLifecycleEvents.SERVER_STARTED.register(this::onServerStarted);
		ServerLifecycleEvents.SERVER_STOPPING.register(this::onServerStopping);

		ServerMessageEvents.CHAT_MESSAGE.register((message, sender, parameters) -> {
			if (!config.forwardChat) {
				return;
			}
			String text = TextUtil.toPlainText(parameters.decorate(message.decoratedContent()));
			bridge.send(text, sender.getGameProfile().getName(), config.avatarUrl(sender.getGameProfile().getName()));
		});

		ServerMessageEvents.COMMAND_MESSAGE.register((message, source, parameters) -> {
			if (!config.forwardChat) {
				return;
			}
			String text = TextUtil.toPlainText(parameters.decorate(message.decoratedContent()));
			String name = source.getTextName();
			bridge.send(text, "Server".equals(name) ? null : name, config.avatarUrl(name));
		});

		// Everything the server prints into chat funnels through PlayerList#broadcastSystemMessage,
		// which is where join / leave / death / advancement announcements come from as well.
		ServerMessageEvents.GAME_MESSAGE.register((server, message, overlay) -> {
			if (overlay || !shouldForward(translationKey(message))) {
				return;
			}
			String actor = actorOf(message);
			bridge.send(TextUtil.toPlainText(message), actor, config.avatarUrl(profileNameOf(actor)));
		});

		CommandRegistrationCallback.EVENT.register(this::registerCommand);
	}

	private void onServerStarted(MinecraftServer server) {
		this.server = server;
		bridge.start(server);
	}

	private void onServerStopping(MinecraftServer server) {
		bridge.stop();
		this.server = null;
	}

	private boolean shouldForward(String key) {
		if (key.startsWith("multiplayer.player.joined") || key.startsWith("multiplayer.player.left")) {
			return config.forwardJoinLeave;
		}
		if (key.startsWith("death.")) {
			return config.forwardDeaths;
		}
		if (key.startsWith("chat.type.advancement.")) {
			return config.forwardAdvancements;
		}
		return config.forwardOtherGameMessages;
	}

	private void handleDiscordMessage(DiscordBridge.Inbound inbound) {
		MinecraftServer server = this.server;
		if (server == null || !config.echoDiscordChat) {
			return;
		}
		server.getPlayerList().broadcastSystemMessage(
				TextUtil.discordToChat(inbound.authorName(), inbound.text()), false);
	}

	private void handleDiscordCommand(DiscordBridge.ConsoleCommand request) {
		MinecraftServer server = this.server;
		if (server == null) {
			return;
		}

		server.executeIfPossible(() -> {
			List<String> output = new ArrayList<>();
			CommandSourceStack source = server.createCommandSourceStack()
					.withSource(new CollectingCommandSource(config.showCommandOutput, output));

			try {
				server.getCommands().performPrefixedCommand(source, request.command());
			} catch (RuntimeException e) {
				output.add("The command crashed: " + e.getMessage());
				LOGGER.error("Command from Discord failed: {}", request.command(), e);
			}

			if (!config.showCommandOutput) {
				return;
			}

			StringBuilder reply = new StringBuilder("> ").append(request.command());
			for (String line : output) {
				if (!line.isBlank()) {
					reply.append('\n').append(line);
				}
			}
			if (output.stream().allMatch(String::isBlank)) {
				reply.append("\n(executed, no output)");
			}

			bridge.send(reply.toString());
		});
	}

	private void registerCommand(CommandDispatcher<CommandSourceStack> dispatcher, CommandBuildContext contexts,
			Commands.CommandSelection selection) {
		dispatcher.register(Commands.literal(MOD_ID)
				.then(Commands.literal("status").executes(context -> sendStatus(context.getSource())))
				.then(Commands.literal("test")
						.requires(source -> source.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.executes(context -> sendTest(context.getSource())))
				.then(Commands.literal("reload")
						.requires(source -> source.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.executes(context -> reload(context.getSource())))
				.then(Commands.literal("cmd")
						.requires(source -> source.hasPermission(Commands.LEVEL_GAMEMASTERS))
						.then(Commands.argument("command", StringArgumentType.greedyString())
								.executes(context -> runConsoleCommand(context.getSource(),
										StringArgumentType.getString(context, "command"))))));
	}

	private int sendStatus(CommandSourceStack source) {
		source.sendSuccess(() -> Component.literal("DiscordLink").withStyle(ChatFormatting.GOLD), false);
		source.sendSuccess(() -> Component.literal("Config: " + DiscordlinkConfig.path()), false);
		source.sendSuccess(() -> Component.literal("Channel: "
				+ (config.channelId.isBlank() ? "not set" : config.channelId)), false);
		source.sendSuccess(() -> Component.literal("Webhook: "
				+ (config.webhookUrl.isBlank() ? "not set, sending as the bot" : "configured")), false);
		source.sendSuccess(() -> Component.literal("Allowed IDs: "
				+ (config.allowedUserIds.isEmpty() ? "none" : String.join(", ", config.allowedUserIds))), false);
		source.sendSuccess(() -> Component.literal("Avatars: "
				+ (config.usePlayerAvatars && !config.webhookUrl.isBlank() ? config.avatarApi : "disabled")), false);

		Component state = bridge.isConnected()
				? Component.literal("connected").withStyle(ChatFormatting.GREEN)
				: Component.literal("not connected").withStyle(ChatFormatting.RED);
		source.sendSuccess(() -> Component.literal("Discord: ").append(state), false);
		return 1;
	}

	private int sendTest(CommandSourceStack source) {
		if (!bridge.isConnected()) {
			source.sendFailure(Component.literal("Not connected to Discord. Check the server log and the config."));
			return 0;
		}
		bridge.send("Test message from " + source.getTextName());
		source.sendSuccess(() -> Component.literal("Sent a test message to Discord."), false);
		return 1;
	}

	private int reload(CommandSourceStack source) {
		bridge.stop();
		this.config = DiscordlinkConfig.load(this);
		MinecraftServer server = this.server;
		if (server != null) {
			bridge.start(server);
		}
		source.sendSuccess(() -> Component.literal("Configuration reloaded."), false);
		return 1;
	}

	private int runConsoleCommand(CommandSourceStack source, String command) {
		List<String> output = new ArrayList<>();
		CommandSourceStack console = source.withSource(new CollectingCommandSource(true, output));

		source.getServer().getCommands().performPrefixedCommand(console, command);

		for (String line : output) {
			if (!line.isBlank()) {
				source.sendSystemMessage(Component.literal(line));
			}
		}
		bridge.send("Console command by " + source.getTextName() + ": " + command);
		return 1;
	}

	/** Collects command output so it can be relayed to Discord or back to the sender. */
	private static final class CollectingCommandSource implements CommandSource {
		private final boolean collectSuccess;
		private final List<String> output;

		CollectingCommandSource(boolean collectSuccess, List<String> output) {
			this.collectSuccess = collectSuccess;
			this.output = output;
		}

		@Override
		public void sendSystemMessage(Component component) {
			String text = TextUtil.toPlainText(component);
			if (!text.isEmpty()) {
				output.add(text);
			}
		}

		@Override
		public boolean acceptsSuccess() {
			return collectSuccess;
		}

		@Override
		public boolean acceptsFailure() {
			return true;
		}

		@Override
		public boolean shouldInformAdmins() {
			return false;
		}
	}

	private static String translationKey(Component component) {
		if (component != null && component.getContents() instanceof TranslatableContents translatable) {
			return translatable.getKey();
		}
		return "";
	}

	/**
	 * Best effort extraction of the player a system message is about, so the Discord message
	 * can be attributed to the right in-game player.
	 */
	private static String actorOf(Component component) {
		if (component == null || !(component.getContents() instanceof TranslatableContents translatable)) {
			return null;
		}
		for (Object arg : translatable.getArgs()) {
			if (arg instanceof Component argComponent) {
				String name = TextUtil.toPlainText(argComponent);
				if (!name.isBlank()) {
					return name;
				}
			}
		}
		return null;
	}

	/**
	 * Resolves the online profile a display name belongs to, so the skin api receives the real
	 * username even when a message was decorated with a nickname or prefix.
	 */
	private String profileNameOf(String displayName) {
		MinecraftServer server = this.server;
		if (server == null || displayName == null || displayName.isBlank()) {
			return displayName;
		}

		ServerPlayer player = server.getPlayerList().getPlayerByName(displayName);
		if (player != null) {
			return player.getGameProfile().getName();
		}
		for (ServerPlayer online : server.getPlayerList().getPlayers()) {
			if (online.getDisplayName().getString().equals(displayName)) {
				return online.getGameProfile().getName();
			}
		}
		return displayName;
	}

	public DiscordlinkConfig config() {
		return config;
	}

	public DiscordBridge bridge() {
		return bridge;
	}

	public MinecraftServer server() {
		return server;
	}

	public Logger getLogger() {
		return LOGGER;
	}
}
