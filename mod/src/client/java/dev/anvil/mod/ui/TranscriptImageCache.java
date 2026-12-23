package dev.anvil.mod.ui;

import com.mojang.blaze3d.platform.NativeImage;

import dev.anvil.core.message.ContentBlock;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.imageio.ImageIO;

/**
 * Caches decoded tool-result {@link ContentBlock.Image} attachments as GPU textures
 * registered on {@link TextureManager}.
 *
 * <p>All methods must be called on the Minecraft render/client thread.
 */
public final class TranscriptImageCache {

	private static final Logger LOG = Logger.getLogger(TranscriptImageCache.class.getName());
	private static final int MAX_CACHED_TEXTURES = TranscriptStore.MAX_RETAINED_IMAGES;
	private static final int MAX_FAILED_ENTRIES = 64;

	private static final Map<CacheKey, CachedTexture> CACHE = new LinkedHashMap<>(16, 0.75f, true);
	private static final Map<CacheKey, Boolean> FAILED = new LinkedHashMap<>(16, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<CacheKey, Boolean> eldest) {
			return size() > MAX_FAILED_ENTRIES;
		}
	};

	private TranscriptImageCache() {}

	public record CachedTexture(Identifier id, int width, int height, TextureResources resources) {}

	private record CacheKey(long entryId, int imageIndex, int identityHash) {}

	/**
	 * Returns a cached GPU texture for the given transcript image, decoding and uploading it once.
	 * Returns {@code null} if decoding fails or the texture manager is unavailable.
	 */
	public static CachedTexture getOrCreate(long entryId, int imageIndex, ContentBlock.Image image) {
		if (image == null || image.base64Data().isBlank()) {
			return null;
		}
		int identityHash = System.identityHashCode(image);
		CacheKey key = new CacheKey(entryId, imageIndex, identityHash);
		CachedTexture existing = CACHE.get(key);
		if (existing != null) {
			return existing;
		}
		if (Boolean.TRUE.equals(FAILED.get(key))) {
			return null;
		}

		Minecraft minecraft = Minecraft.getInstance();
		if (minecraft == null) {
			return null;
		}
		TextureManager textureManager = minecraft.getTextureManager();
		if (textureManager == null) {
			return null;
		}

		CachedTexture created = decodeAndRegister(textureManager, entryId, imageIndex, identityHash, image);
		if (created == null) {
			FAILED.put(key, Boolean.TRUE);
			return null;
		}

		evictIfNeeded(textureManager);
		CACHE.put(key, created);
		return created;
	}

	/**
	 * Releases all cached GPU textures from {@link TextureManager} and frees their GPU resources.
	 */
	public static void clear() {
		Minecraft minecraft = Minecraft.getInstance();
		TextureManager textureManager = minecraft == null ? null : minecraft.getTextureManager();
		for (CachedTexture texture : CACHE.values()) {
			releaseTexture(textureManager, texture);
		}
		CACHE.clear();
		FAILED.clear();
	}

	private static CachedTexture decodeAndRegister(
			TextureManager textureManager,
			long entryId,
			int imageIndex,
			int identityHash,
			ContentBlock.Image image
	) {
		try {
			byte[] bytes = Base64.getDecoder().decode(image.base64Data());
			BufferedImage buffered = ImageIO.read(new ByteArrayInputStream(bytes));
			if (buffered == null || buffered.getWidth() <= 0 || buffered.getHeight() <= 0) {
				LOG.warning("Failed to decode transcript image for entry " + entryId + " index " + imageIndex);
				return null;
			}
			int width = buffered.getWidth();
			int height = buffered.getHeight();
			Identifier id = Identifier.fromNamespaceAndPath(
					"anvil",
					"transcript_img_" + entryId + "_" + imageIndex + "_" + Integer.toHexString(identityHash)
			);
			TextureResources resources;
			try (NativeImage nativeImage = new NativeImage(width, height, false)) {
				for (int y = 0; y < height; y++) {
					for (int x = 0; x < width; x++) {
						nativeImage.setPixel(x, y, buffered.getRGB(x, y));
					}
				}
				resources = TextureResources.from2dImage(id::toString, nativeImage);
			}
			try {
				textureManager.registerProvider(id, new ExternalTextureProvider(resources));
			} catch (Exception e) {
				try {
					resources.close();
				} catch (Exception closeEx) {
					e.addSuppressed(closeEx);
				}
				throw e;
			}
			return new CachedTexture(id, width, height, resources);
		} catch (Exception e) {
			LOG.log(Level.WARNING, "Unable to upload transcript image texture for entry " + entryId, e);
			return null;
		}
	}

	private static void evictIfNeeded(TextureManager textureManager) {
		Iterator<Map.Entry<CacheKey, CachedTexture>> it = CACHE.entrySet().iterator();
		while (CACHE.size() >= MAX_CACHED_TEXTURES && it.hasNext()) {
			Map.Entry<CacheKey, CachedTexture> oldest = it.next();
			releaseTexture(textureManager, oldest.getValue());
			it.remove();
		}
	}

	private static void releaseTexture(TextureManager textureManager, CachedTexture texture) {
		if (textureManager != null) {
			try {
				textureManager.release(texture.id());
			} catch (Exception e) {
				LOG.log(Level.FINE, "Failed to release texture " + texture.id(), e);
			}
		}
		try {
			texture.resources().close();
		} catch (Exception e) {
			LOG.log(Level.FINE, "Failed to close texture resources " + texture.id(), e);
		}
	}
}
