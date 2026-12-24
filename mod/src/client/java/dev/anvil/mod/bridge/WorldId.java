package dev.anvil.mod.bridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/**
 * Identifies the world a conversation belongs to. Built from the save folder or the server address, never
 * from a display name, since those can repeat.
 */
public record WorldId(String key) {

	private static final int MAX_SLUG_CHARS = 40;

	public WorldId {
		Objects.requireNonNull(key, "key must not be null");
	}

	public static WorldId singleplayer(String saveFolder) {
		return new WorldId("sp:" + saveFolder);
	}

	public static WorldId multiplayer(String address) {
		String host = address.strip().toLowerCase(Locale.ROOT);
		if (host.endsWith(":25565")) {
			host = host.substring(0, host.length() - ":25565".length());
		}
		return new WorldId("mp:" + (host.endsWith(".") ? host.substring(0, host.length() - 1) : host));
	}

	/** A folder name that is readable, safe on every file system, and unique to the key. */
	public String directoryName() {
		String slug = key.replaceAll("[^A-Za-z0-9._-]", "-");
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
			return slug.substring(0, Math.min(MAX_SLUG_CHARS, slug.length())) + "-" + HexFormat.of().formatHex(hash, 0, 6);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is required by the Java platform", e);
		}
	}
}
