package com.chresh.discordlink;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.KeybindContents;
import net.minecraft.network.chat.contents.LiteralContents;
import net.minecraft.network.chat.contents.NbtContents;
import net.minecraft.network.chat.contents.ScoreContents;
import net.minecraft.network.chat.contents.SelectorContents;
import net.minecraft.network.chat.contents.TranslatableContents;

/**
 * Helpers to move text between Minecraft's chat components and Discord's plain text.
 */
public final class TextUtil {
	private TextUtil() {
	}

	/**
	 * Flattens a chat component into plain text, resolving translations, {@code %s}
	 * arguments, scores, selectors and NBT where possible.
	 */
	public static String toPlainText(Component component) {
		if (component == null) {
			return "";
		}

		try {
			// Component.visit resolves TranslatableContents through the bundled en_us language
			// file and walks every sibling, which is exactly what we need here.
			String flat = component.getString();
			if (flat != null && !flat.isBlank()) {
				return flat.replaceAll("\n", "  ").trim();
			}
		} catch (RuntimeException ignored) {
			// Fall through to the manual walk below.
		}

		StringBuilder builder = new StringBuilder();
		append(component, builder, 0);
		return builder.toString().replaceAll("\n", "  ").trim();
	}

	private static void append(Component component, StringBuilder out, int depth) {
		if (component == null || depth > 16) {
			return;
		}

		var contents = component.getContents();
		if (contents instanceof LiteralContents literal) {
			out.append(literal.text());
		} else if (contents instanceof TranslatableContents translatable) {
			String template = translatable.getFallback();
			if (template == null || template.isBlank()) {
				template = net.minecraft.locale.Language.getInstance().getOrDefault(translatable.getKey(), translatable.getKey());
			}
			out.append(format(template, translatable.getArgs()));
		} else if (contents instanceof KeybindContents keybind) {
			out.append('<').append(keybind.getName()).append('>');
		} else if (contents instanceof ScoreContents score) {
			out.append(score.getName());
		} else if (contents instanceof NbtContents nbt) {
			out.append(nbt.getNbtPath());
		} else if (contents instanceof SelectorContents selector) {
			out.append(selector.getPattern());
		}

		for (Component sibling : component.getSiblings()) {
			append(sibling, out, depth + 1);
		}
	}

	private static String format(String template, Object[] args) {
		if (args == null || args.length == 0) {
			return template;
		}

		Object[] resolved = new Object[args.length];
		for (int i = 0; i < args.length; i++) {
			resolved[i] = resolveArgument(args[i]);
		}

		try {
			return String.format(template, resolved);
		} catch (RuntimeException e) {
			return template;
		}
	}

	private static Object resolveArgument(Object arg) {
		if (arg instanceof Component component) {
			return toPlainText(component);
		}
		if (arg instanceof net.minecraft.world.entity.Entity entity) {
			return entity.getName().getString();
		}
		if (arg instanceof net.minecraft.world.item.ItemStack stack) {
			return stack.getHoverName().getString();
		}
		if (arg instanceof net.minecraft.world.effect.MobEffectInstance effect) {
			return effect.getEffect().getDescriptionId();
		}
		return arg;
	}

	/**
	 * Builds the in-game representation of a message that came from Discord.
	 */
	public static Component discordToChat(String author, String message) {
		MutableComponent prefix = Component.literal("[Discord] ").withStyle(ChatFormatting.DARK_AQUA, ChatFormatting.BOLD);
		MutableComponent name = Component.literal("<" + author + "> ").withStyle(ChatFormatting.GOLD);
		name.setStyle(name.getStyle().withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, author + " ")));

		MutableComponent body = Component.literal(message).withStyle(ChatFormatting.WHITE);
		body.setStyle(body.getStyle().withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, message)));

		return prefix.append(name).append(body);
	}

	/**
	 * Escapes a string so that it cannot be mistaken for a chat component by other mods.
	 */
	public static String sanitize(String text) {
		return text == null ? "" : text.replace("\r", "").replace("\n", "  ").trim();
	}
}
