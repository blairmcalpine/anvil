package dev.anvil.mod.render;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.QuadInstance;

import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import org.joml.Vector3fc;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Meshes a {@link RegionSnapshot} using live Minecraft {@link BlockStateModelSet},
 * {@link ModelBlockRenderer}, and {@link FluidRenderer} into compact vertex buffers matching
 * {@link DefaultVertexFormat#BLOCK} (28 bytes/vertex: Position RGB32F, Color RGBA8_UNORM,
 * UV0 RG32F, UV2 RG16_SINT).
 */
public final class RegionMesher {

	public static final int VERTEX_STRIDE = 28;
	public static final int FLOATS_PER_QUAD = 4 * 6; // 4 vertices * (x, y, z, u, v, packedColor)

	private static final int FULL_BRIGHT_UV = 240;

	private RegionMesher() {}

	public static RegionMesh mesh(
			Minecraft client,
			RegionSnapshot snapshot,
			Integer cutY,
			List<String> hideGlobs,
			String lightingMode
	) {
		boolean inspection = lightingMode == null || !"world".equalsIgnoreCase(lightingMode.trim());
		RegionBlockView view = new RegionBlockView(snapshot, cutY, hideGlobs, inspection);

		BlockStateModelSet modelSet = client.getModelManager().getBlockStateModelSet();
		ModelBlockRenderer blockRenderer = new ModelBlockRenderer(true, false, client.getBlockColors());
		FluidRenderer fluidRenderer = new FluidRenderer(client.getModelManager().getFluidStateModelSet());

		QuadBuffer solid = new QuadBuffer();
		List<TranslucentQuad> translucent = new ArrayList<>();

		int nonAirBlocks = 0;
		Map<String, Integer> counts = new LinkedHashMap<>();
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		int maxY = view.effectiveMaxY();

		for (int y = snapshot.minY(); y <= maxY; y++) {
			for (int z = snapshot.minZ(); z <= snapshot.maxZ(); z++) {
				for (int x = snapshot.minX(); x <= snapshot.maxX(); x++) {
					pos.set(x, y, z);
					BlockState state = view.getBlockState(pos);
					if (state.isAir()) {
						continue;
					}
					nonAirBlocks++;
					String shortId = shortBlockId(state);
					counts.merge(shortId, 1, Integer::sum);

					float ox = x - snapshot.minX();
					float oy = y - snapshot.minY();
					float oz = z - snapshot.minZ();

					FluidState fluid = state.getFluidState();
					if (!fluid.isEmpty()) {
						fluidRenderer.tesselate(
								view,
								pos,
								(layer, fx, fy, fz, quad, color, brightness, lightCoords) ->
										emitFluidQuad(
												layer,
												solid,
												translucent,
												ox + fx,
												oy + fy,
												oz + fz,
												quad,
												color,
												brightness,
												lightCoords,
												inspection
										),
								state,
								fluid
						);
					}

					if (state.getRenderShape() == RenderShape.MODEL) {
						BlockStateModel model = modelSet.get(state);
						long seed = state.getSeed(pos);
						blockRenderer.tesselateBlock(
								(bx, by, bz, quad, instance) -> emitBlockQuad(
										solid,
										translucent,
										bx,
										by,
										bz,
										quad,
										instance,
										inspection
								),
								ox,
								oy,
								oz,
								view,
								pos,
								state,
								model,
								seed
						);
					}
				}
			}
		}

		List<Map.Entry<String, Integer>> topMaterials = counts.entrySet().stream()
				.sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
				.limit(8)
				.toList();

		return new RegionMesh(
				snapshot.minX(),
				snapshot.minY(),
				snapshot.minZ(),
				snapshot.sizeX(),
				maxY - snapshot.minY() + 1,
				snapshot.sizeZ(),
				nonAirBlocks,
				inspection,
				solid.toVertexBuffer(),
				solid.quadCount,
				translucent,
				topMaterials
		);
	}

	private static void emitBlockQuad(
			QuadBuffer solid,
			List<TranslucentQuad> translucent,
			float ox,
			float oy,
			float oz,
			BakedQuad quad,
			QuadInstance instance,
			boolean inspection
	) {
		BakedQuad.MaterialInfo mat = quad.materialInfo();
		boolean isTranslucent = mat != null && mat.layer() == ChunkSectionLayer.TRANSLUCENT;
		int baseArgb = instance.getColor();
		float faceFloor = inspection ? inspectionFaceFactor(quad.direction()) : 0.0f;

		if (!isTranslucent) {
			for (int i = 0; i < BakedQuad.VERTEX_COUNT; i++) {
				Vector3fc p = quad.position(i);
				long packedUv = quad.packedUV(i);
				float u = UVPair.unpackU(packedUv);
				float v = UVPair.unpackV(packedUv);
				float br = inspection
						? Math.max(faceFloor, (instance.getBrightness(i) & 0xFF) / 255.0f)
						: (instance.getBrightness(i) & 0xFF) / 255.0f;
				int rgba = packRgba(baseArgb, br);
				int light = inspection ? 0 : instance.getLightCoordsWithEmission(i, mat != null ? mat.lightEmission() : 0);
				int u2 = inspection ? FULL_BRIGHT_UV : (light & 0xFF);
				int v2 = inspection ? FULL_BRIGHT_UV : ((light >>> 16) & 0xFF);
				solid.putVertex(ox + p.x(), oy + p.y(), oz + p.z(), rgba, u, v, (short) u2, (short) v2);
			}
			solid.quadCount++;
		} else {
			float[] data = new float[4 * 3];
			float[] uvs = new float[4 * 2];
			int[] rgbas = new int[4];
			short[] u2s = new short[4];
			short[] v2s = new short[4];
			float cx = 0.0f;
			float cy = 0.0f;
			float cz = 0.0f;
			for (int i = 0; i < BakedQuad.VERTEX_COUNT; i++) {
				Vector3fc p = quad.position(i);
				float vx = ox + p.x();
				float vy = oy + p.y();
				float vz = oz + p.z();
				cx += vx;
				cy += vy;
				cz += vz;
				data[i * 3] = vx;
				data[i * 3 + 1] = vy;
				data[i * 3 + 2] = vz;
				long packedUv = quad.packedUV(i);
				uvs[i * 2] = UVPair.unpackU(packedUv);
				uvs[i * 2 + 1] = UVPair.unpackV(packedUv);
				float br = inspection
						? Math.max(faceFloor, (instance.getBrightness(i) & 0xFF) / 255.0f)
						: (instance.getBrightness(i) & 0xFF) / 255.0f;
				rgbas[i] = packRgba(baseArgb, br);
				int light = inspection ? 0 : instance.getLightCoordsWithEmission(i, mat != null ? mat.lightEmission() : 0);
				u2s[i] = (short) (inspection ? FULL_BRIGHT_UV : (light & 0xFF));
				v2s[i] = (short) (inspection ? FULL_BRIGHT_UV : ((light >>> 16) & 0xFF));
			}
			translucent.add(new TranslucentQuad(cx * 0.25f, cy * 0.25f, cz * 0.25f, data, uvs, rgbas, u2s, v2s));
		}
	}

	private static void emitFluidQuad(
			ChunkSectionLayer layer,
			QuadBuffer solid,
			List<TranslucentQuad> translucent,
			float ox,
			float oy,
			float oz,
			BakedQuad quad,
			int color,
			int brightness,
			int lightCoords,
			boolean inspection
	) {
		boolean isTranslucent = layer == ChunkSectionLayer.TRANSLUCENT;
		float br = Math.max(0.0f, Math.min(1.0f, (brightness & 0xFF) / 255.0f));
		if (inspection) {
			br = Math.max(inspectionFaceFactor(quad.direction()), br);
		}
		int rgba = packRgba(color, br);
		short u2 = (short) (inspection ? FULL_BRIGHT_UV : (lightCoords & 0xFF));
		short v2 = (short) (inspection ? FULL_BRIGHT_UV : ((lightCoords >>> 16) & 0xFF));

		if (!isTranslucent) {
			for (int i = 0; i < BakedQuad.VERTEX_COUNT; i++) {
				Vector3fc p = quad.position(i);
				long packedUv = quad.packedUV(i);
				solid.putVertex(
						ox + p.x(),
						oy + p.y(),
						oz + p.z(),
						rgba,
						UVPair.unpackU(packedUv),
						UVPair.unpackV(packedUv),
						u2,
						v2
				);
			}
			solid.quadCount++;
		} else {
			float[] data = new float[4 * 3];
			float[] uvs = new float[4 * 2];
			int[] rgbas = new int[4];
			short[] u2s = new short[4];
			short[] v2s = new short[4];
			float cx = 0.0f;
			float cy = 0.0f;
			float cz = 0.0f;
			for (int i = 0; i < BakedQuad.VERTEX_COUNT; i++) {
				Vector3fc p = quad.position(i);
				float vx = ox + p.x();
				float vy = oy + p.y();
				float vz = oz + p.z();
				cx += vx;
				cy += vy;
				cz += vz;
				data[i * 3] = vx;
				data[i * 3 + 1] = vy;
				data[i * 3 + 2] = vz;
				long packedUv = quad.packedUV(i);
				uvs[i * 2] = UVPair.unpackU(packedUv);
				uvs[i * 2 + 1] = UVPair.unpackV(packedUv);
				rgbas[i] = rgba;
				u2s[i] = u2;
				v2s[i] = v2;
			}
			translucent.add(new TranslucentQuad(cx * 0.25f, cy * 0.25f, cz * 0.25f, data, uvs, rgbas, u2s, v2s));
		}
	}

	/** Neutral directional shade floor so dark interiors and north walls remain legible. */
	private static float inspectionFaceFactor(Direction dir) {
		if (dir == null) {
			return 0.85f;
		}
		return switch (dir) {
			case UP -> 0.96f;
			case DOWN -> 0.62f;
			case NORTH, SOUTH -> 0.84f;
			case EAST, WEST -> 0.74f;
		};
	}

	/** Packs ARGB + scalar brightness into little-endian RGBA8 bytes expected by {@code DefaultVertexFormat.BLOCK}. */
	private static int packRgba(int argb, float brightness) {
		int a = (argb >>> 24) & 0xFF;
		if (a == 0) {
			a = 255;
		}
		int r = clampByte(Math.round(((argb >>> 16) & 0xFF) * brightness));
		int g = clampByte(Math.round(((argb >>> 8) & 0xFF) * brightness));
		int b = clampByte(Math.round((argb & 0xFF) * brightness));
		return r | (g << 8) | (b << 16) | (a << 24);
	}

	private static int clampByte(int v) {
		return Math.max(0, Math.min(255, v));
	}

	private static String shortBlockId(BlockState state) {
		String full = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
		int colon = full.indexOf(':');
		return colon >= 0 ? full.substring(colon + 1) : full;
	}

	/** Compact growable byte buffer storing {@link DefaultVertexFormat#BLOCK} vertices (28 bytes each). */
	private static final class QuadBuffer {
		private byte[] bytes = new byte[4096 * VERTEX_STRIDE];
		private int offset = 0;
		private int quadCount = 0;

		void putVertex(float x, float y, float z, int rgba, float u, float v, short u2, short v2) {
			if (offset + VERTEX_STRIDE > bytes.length) {
				bytes = Arrays.copyOf(bytes, bytes.length * 2);
			}
			putInt(Float.floatToRawIntBits(x));
			putInt(Float.floatToRawIntBits(y));
			putInt(Float.floatToRawIntBits(z));
			putInt(rgba);
			putInt(Float.floatToRawIntBits(u));
			putInt(Float.floatToRawIntBits(v));
			putShort(u2);
			putShort(v2);
		}

		private void putInt(int value) {
			bytes[offset++] = (byte) value;
			bytes[offset++] = (byte) (value >>> 8);
			bytes[offset++] = (byte) (value >>> 16);
			bytes[offset++] = (byte) (value >>> 24);
		}

		private void putShort(short value) {
			bytes[offset++] = (byte) value;
			bytes[offset++] = (byte) (value >>> 8);
		}

		ByteBuffer toVertexBuffer() {
			ByteBuffer buf = ByteBuffer.allocateDirect(offset).order(ByteOrder.nativeOrder());
			buf.put(bytes, 0, offset);
			buf.flip();
			return buf;
		}
	}

	public record TranslucentQuad(
			float cx,
			float cy,
			float cz,
			float[] positions,
			float[] uvs,
			int[] rgbas,
			short[] u2s,
			short[] v2s
	) {}

	public record RegionMesh(
			int originX,
			int originY,
			int originZ,
			int sizeX,
			int sizeY,
			int sizeZ,
			int nonAirBlocks,
			boolean inspectionLighting,
			ByteBuffer solidVertices,
			int solidQuadCount,
			List<TranslucentQuad> translucentQuads,
			List<Map.Entry<String, Integer>> topMaterials
	) {
		/** Returns translucent quads sorted back-to-front relative to a region-local camera position. */
		public ByteBuffer sortedTranslucentVertices(float camLocalX, float camLocalY, float camLocalZ) {
			if (translucentQuads.isEmpty()) {
				return ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder());
			}
			List<TranslucentQuad> sorted = new ArrayList<>(translucentQuads);
			sorted.sort((a, b) -> {
				float da = distSq(a.cx, a.cy, a.cz, camLocalX, camLocalY, camLocalZ);
				float db = distSq(b.cx, b.cy, b.cz, camLocalX, camLocalY, camLocalZ);
				return Float.compare(db, da);
			});
			ByteBuffer buf = ByteBuffer.allocateDirect(sorted.size() * 4 * VERTEX_STRIDE).order(ByteOrder.nativeOrder());
			for (TranslucentQuad q : sorted) {
				for (int i = 0; i < 4; i++) {
					buf.putFloat(q.positions[i * 3]);
					buf.putFloat(q.positions[i * 3 + 1]);
					buf.putFloat(q.positions[i * 3 + 2]);
					buf.putInt(q.rgbas[i]);
					buf.putFloat(q.uvs[i * 2]);
					buf.putFloat(q.uvs[i * 2 + 1]);
					buf.putShort(q.u2s[i]);
					buf.putShort(q.v2s[i]);
				}
			}
			buf.flip();
			return buf;
		}

		private static float distSq(float ax, float ay, float az, float bx, float by, float bz) {
			float dx = ax - bx;
			float dy = ay - by;
			float dz = az - bz;
			return dx * dx + dy * dy + dz * dz;
		}
	}
}
