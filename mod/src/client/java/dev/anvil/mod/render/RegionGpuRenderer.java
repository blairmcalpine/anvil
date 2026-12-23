package dev.anvil.mod.render;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import dev.anvil.mod.builder.RegionRenderer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.BlockRenderPipelineVariant;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.data.AtlasIds;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Stroke;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

/**
 * Standalone offscreen RenderPearl region renderer.
 *
 * <p>Uses a dedicated {@link TextureTarget} ({@code RGBA8_UNORM} + {@code D32_FLOAT}) and
 * precompiled {@link RenderPipelines#block} pipelines ({@link BlockRenderPipelineVariant#CUTOUT}
 * and {@link BlockRenderPipelineVariant#TRANSLUCENT}) with MC {@code 26.4.1} Reverse-Z depth
 * ({@code CompareOp.GREATER_THAN_OR_EQUAL}, depth cleared to {@code 0.0}). Never touches
 * {@code mainRenderTarget()}, {@code LevelRenderer}, {@code ViewArea}, or Sodium.
 */
public final class RegionGpuRenderer {

	private static final int PANEL_W = 480;
	private static final int PANEL_H = 360;
	private static final int SHEET_W = PANEL_W * 2;
	private static final int SHEET_H = PANEL_H * 2;
	private static final float JPEG_QUALITY = 0.85f;
	private static final long READBACK_TIMEOUT_SECONDS = 5;

	private static final Color BG_COLOR = new Color(0x1E2530);
	private static final Vector4f CLEAR_COLOR = new Vector4f(0x1E / 255.0f, 0x25 / 255.0f, 0x30 / 255.0f, 1.0f);
	private static final Color LABEL_BG = new Color(0, 0, 0, 165);
	private static final Color HIGHLIGHT_COLOR = new Color(0xFF33CC);

	private static final int PROJECTION_UBO_SIZE = 64; // mat4
	private static final int DYNAMIC_TRANSFORMS_UBO_SIZE = 160; // mat4 + mat4 + vec4 + vec3 + pad
	private static final int FOG_UBO_SIZE = 48; // vec4 + 6 floats + pad

	private static final int[][] BOX_EDGES = {
		{0, 1}, {1, 2}, {2, 3}, {3, 0},
		{4, 5}, {5, 6}, {6, 7}, {7, 4},
		{0, 4}, {1, 5}, {2, 6}, {3, 7}
	};

	private static TextureTarget target;
	private static GpuBuffer projectionUbo;
	private static GpuBuffer dynamicTransformsUbo;
	private static GpuBuffer fogUbo;
	private static GpuTexture whiteLightmap;
	private static GpuTextureView whiteLightmapView;

	private RegionGpuRenderer() {}

	/**
	 * Renders a labeled 2x2 contact sheet using live Minecraft textures and models.
	 * Must be called from a non-render worker thread; schedules GPU work on the client thread
	 * and awaits async {@link Screenshot#takeScreenshot} readback without blocking the client loop.
	 */
	public static RegionRenderer.RenderedSheet renderContactSheet(
			Minecraft client,
			RegionSnapshot snapshot,
			RegionRenderer.RenderOptions options,
			String lightingMode
	) throws Exception {
		RegionRenderer.RenderOptions opts = options != null
				? options
				: new RegionRenderer.RenderOptions(null, "overview", List.of(), List.of());
		CompletableFuture<RegionRenderer.RenderedSheet> future = new CompletableFuture<>();
		client.execute(() -> {
			try {
				RegionMesher.RegionMesh mesh = RegionMesher.mesh(
						client,
						snapshot,
						opts.cutY(),
						opts.hideGlobs(),
						lightingMode
				);
				List<PanelSpec> panels = buildPanels(mesh, opts.preset());
				renderPanelsAsync(client, mesh, SHEET_W, SHEET_H, panels, img -> {
					try {
						Graphics2D g = img.createGraphics();
						try {
							g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
							for (PanelSpec panel : panels) {
								g.setClip(panel.ox, panel.oy, panel.w, panel.h);
								g.translate(panel.ox, panel.oy);
								drawHighlightWireframes(
										g,
										panel.proj,
										panel.view,
										mesh.originX(),
										mesh.originY(),
										mesh.originZ(),
										panel.w,
										panel.h,
										opts.highlights()
								);
								if (panel.drawYRuler) {
									drawYRuler(g, panel.proj, panel.view, mesh.originY(), mesh.sizeY(), panel.h);
								}
								g.translate(-panel.ox, -panel.oy);
								if (panel.drawLegend) {
									drawAxisLegend(g, panel.ox + 12, panel.oy + panel.h - 12);
								}
								g.setClip(null);
								drawLabelPill(g, panel.ox, panel.oy, panel.label);
							}
							g.setColor(new Color(0x3B4554));
							g.drawLine(PANEL_W, 0, PANEL_W, SHEET_H);
							g.drawLine(0, PANEL_H, SHEET_W, PANEL_H);
						} finally {
							g.dispose();
						}
						byte[] jpegBytes = encodeJpeg(img);
						return new RegionRenderer.RenderedSheet(
								SHEET_W,
								SHEET_H,
								mesh.sizeX(),
								mesh.sizeY(),
								mesh.sizeZ(),
								mesh.nonAirBlocks(),
								jpegBytes.length,
								Base64.getEncoder().encodeToString(jpegBytes),
								mesh.topMaterials()
						);
					} catch (IOException e) {
						throw new RuntimeException(e);
					}
				}, future);
			} catch (Throwable t) {
				future.completeExceptionally(t);
			}
		});
		return future.get(READBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
	}

	/**
	 * Renders a perspective free-camera view using live Minecraft textures and models.
	 * Must be called from a non-render worker thread; schedules GPU work on the client thread
	 * and awaits async {@link Screenshot#takeScreenshot} readback without blocking the client loop.
	 */
	public static RegionRenderer.RenderedImage renderCameraView(
			Minecraft client,
			RegionSnapshot snapshot,
			RegionRenderer.CameraOptions camera,
			String lightingMode
	) throws Exception {
		CompletableFuture<RegionRenderer.RenderedImage> future = new CompletableFuture<>();
		client.execute(() -> {
			try {
				RegionMesher.RegionMesh mesh = RegionMesher.mesh(
						client,
						snapshot,
						camera.cutY(),
						camera.hideGlobs(),
						lightingMode
				);
				int width = camera.width();
				int height = camera.height();

				Vector3f eye = new Vector3f(
						(float) (camera.cx() - mesh.originX()),
						(float) (camera.cy() - mesh.originY()),
						(float) (camera.cz() - mesh.originZ())
				);
				Vector3f look = new Vector3f(
						(float) (camera.tx() - mesh.originX()),
						(float) (camera.ty() - mesh.originY()),
						(float) (camera.tz() - mesh.originZ())
				);
				Vector3f forward = new Vector3f(look).sub(eye);
				if (forward.lengthSquared() < 1e-6f) {
					forward.set(0, 0, -1);
				} else {
					forward.normalize();
				}
				Vector3f up = Math.abs(forward.y) > 0.99f ? new Vector3f(0, 0, 1) : new Vector3f(0, 1, 0);

				boolean isZZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
				float aspect = (float) width / (float) height;
				float zNear = 0.1f;
				float zFar = Math.max(256.0f, eye.distance(look) + mesh.sizeX() + mesh.sizeY() + mesh.sizeZ() + 64.0f);
				// MC 26.4.1 Reverse-Z: swap zFar and zNear in setPerspective.
				Matrix4f proj = new Matrix4f().setPerspective(
						(float) Math.toRadians(camera.fovDeg()),
						aspect,
						zFar,
						zNear,
						isZZeroToOne
				);
				Matrix4f view = new Matrix4f().lookAt(eye, new Vector3f(eye).add(forward), up);
				String meta = String.format(
						Locale.ROOT,
						"cam(%.1f,%.1f,%.1f) -> (%.1f,%.1f,%.1f) fov=%.0f [%d..%d, %d..%d, %d..%d]",
						camera.cx(),
						camera.cy(),
						camera.cz(),
						camera.tx(),
						camera.ty(),
						camera.tz(),
						camera.fovDeg(),
						snapshot.minX(),
						snapshot.maxX(),
						snapshot.minY(),
						mesh.originY() + mesh.sizeY() - 1,
						snapshot.minZ(),
						snapshot.maxZ()
				);
				PanelSpec single = new PanelSpec(0, 0, width, height, proj, view, eye, meta, true, false);
				renderPanelsAsync(client, mesh, width, height, List.of(single), img -> {
					try {
						Graphics2D g = img.createGraphics();
						try {
							g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
							drawHighlightWireframes(
									g,
									proj,
									view,
									mesh.originX(),
									mesh.originY(),
									mesh.originZ(),
									width,
									height,
									camera.highlights()
							);
							drawAxisLegend(g, 14, height - 14);
							drawLabelPill(g, 0, 0, meta);
						} finally {
							g.dispose();
						}
						byte[] jpegBytes = encodeJpeg(img);
						return new RegionRenderer.RenderedImage(
								width,
								height,
								mesh.nonAirBlocks(),
								jpegBytes.length,
								Base64.getEncoder().encodeToString(jpegBytes)
						);
					} catch (IOException e) {
						throw new RuntimeException(e);
					}
				}, future);
			} catch (Throwable t) {
				future.completeExceptionally(t);
			}
		});
		return future.get(READBACK_TIMEOUT_SECONDS, TimeUnit.SECONDS);
	}

	private static List<PanelSpec> buildPanels(RegionMesher.RegionMesh mesh, String rawPreset) {
		String preset = rawPreset == null ? "overview" : rawPreset.trim().toLowerCase(Locale.ROOT);
		if ("elevations".equals(preset)) {
			return List.of(
					orthoPanel(mesh, 0, 0, 0, -1, 0, 0, 1, 0, "North (-Z) Elevation", true),
					orthoPanel(mesh, PANEL_W, 0, 1, 0, 0, 0, 1, 0, "East (+X) Elevation", true),
					orthoPanel(mesh, 0, PANEL_H, 0, 1, 0, 0, 1, 0, "South (+Z) Elevation", true),
					orthoPanel(mesh, PANEL_W, PANEL_H, -1, 0, 0, 0, 1, 0, "West (-X) Elevation", true)
			);
		}
		if ("overview".equals(preset)) {
			return List.of(
					isoPanel(mesh, 0, 0, 1, 0.8f, 1, "SE Iso (+X,+Z)"),
					isoPanel(mesh, PANEL_W, 0, -1, 0.8f, -1, "NW Iso (-X,-Z)"),
					orthoPanel(mesh, 0, PANEL_H, 0, 0, 1, 0, 0, -1, "Top Plan (N=-Z up, W=-X left)", false),
					orthoPanel(mesh, PANEL_W, PANEL_H, 0, 1, 0, 0, 1, 0, "South (+Z) Elevation", true)
			);
		}
		return List.of(
				isoPanel(mesh, 0, 0, -1, 0.8f, -1, "NW (from -X,-Z)"),
				isoPanel(mesh, PANEL_W, 0, 1, 0.8f, -1, "NE (from +X,-Z)"),
				isoPanel(mesh, 0, PANEL_H, -1, 0.8f, 1, "SW (from -X,+Z)"),
				isoPanel(mesh, PANEL_W, PANEL_H, 1, 0.8f, 1, "SE (from +X,+Z)")
		);
	}

	private static PanelSpec isoPanel(
			RegionMesher.RegionMesh mesh,
			int ox,
			int oy,
			float dirX,
			float dirY,
			float dirZ,
			String label
	) {
		float cx = mesh.sizeX() * 0.5f;
		float cy = mesh.sizeY() * 0.5f;
		float cz = mesh.sizeZ() * 0.5f;
		float radius = (float) Math.sqrt(cx * cx + cy * cy + cz * cz) + 0.5f;
		Vector3f dir = new Vector3f(dirX, dirY, dirZ).normalize();
		Vector3f eye = new Vector3f(cx, cy, cz).fma(radius * 2.5f, dir);
		Matrix4f view = new Matrix4f().lookAt(eye, new Vector3f(cx, cy, cz), new Vector3f(0, 1, 0));

		float aspect = (float) PANEL_W / (float) PANEL_H;
		float halfH = radius * 0.96f;
		float halfW = halfH * aspect;
		float depth = radius * 5.0f;
		boolean isZZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
		// MC 26.4.1 Reverse-Z orthographic projection.
		Matrix4f proj = new Matrix4f().setOrtho(-halfW, halfW, -halfH, halfH, depth, 0.1f, isZZeroToOne);
		return new PanelSpec(ox, oy, PANEL_W, PANEL_H, proj, view, eye, label, true, false);
	}

	private static PanelSpec orthoPanel(
			RegionMesher.RegionMesh mesh,
			int ox,
			int oy,
			float dirX,
			float dirZ,
			float dirY,
			float upX,
			float upY,
			float upZ,
			String label,
			boolean drawYRuler
	) {
		float cx = mesh.sizeX() * 0.5f;
		float cy = mesh.sizeY() * 0.5f;
		float cz = mesh.sizeZ() * 0.5f;
		float maxSpan = Math.max(mesh.sizeX(), Math.max(mesh.sizeY(), mesh.sizeZ()));
		Vector3f dir = new Vector3f(dirX, dirY, dirZ).normalize();
		Vector3f eye = new Vector3f(cx, cy, cz).fma(maxSpan * 2.0f + 4.0f, dir);
		Matrix4f view = new Matrix4f().lookAt(eye, new Vector3f(cx, cy, cz), new Vector3f(upX, upY, upZ));

		float fitW = (Math.abs(dirX) > 0.5f) ? mesh.sizeZ() : mesh.sizeX();
		float fitH = (Math.abs(dirY) > 0.5f) ? mesh.sizeZ() : mesh.sizeY();
		float aspect = (float) PANEL_W / (float) PANEL_H;
		float pad = 1.16f;
		float halfH = Math.max(fitH * 0.5f, (fitW * 0.5f) / aspect) * pad;
		float halfW = halfH * aspect;
		float depth = maxSpan * 4.0f + 16.0f;
		boolean isZZeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
		Matrix4f proj = new Matrix4f().setOrtho(-halfW, halfW, -halfH, halfH, depth, 0.1f, isZZeroToOne);
		return new PanelSpec(ox, oy, PANEL_W, PANEL_H, proj, view, eye, label, false, drawYRuler);
	}

	private static <T> void renderPanelsAsync(
			Minecraft client,
			RegionMesher.RegionMesh mesh,
			int targetWidth,
			int targetHeight,
			List<PanelSpec> panels,
			Function<BufferedImage, T> finisher,
			CompletableFuture<T> future
	) {
		ensureResources(targetWidth, targetHeight);
		GpuDevice device = RenderSystem.getDevice();
		CommandEncoder encoder = device.createCommandEncoder();

		uploadZeroFog(encoder, fogUbo);

		TextureAtlas blockAtlas = client.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
		GpuTextureView atlasView = blockAtlas.getTexture().textureView();
		GpuSampler atlasSampler = blockAtlas.getTexture().sampler();
		GpuTextureView lightmapView = mesh.inspectionLighting() ? whiteLightmapView : client.gameRenderer.lightmap();
		GpuSampler lightmapSampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);

		RenderPipeline cutoutPipe = RenderPipelines.block(
				new RenderPipelines.BlockParameters(BlockRenderPipelineVariant.CUTOUT, null)
		);
		RenderPipeline transPipe = RenderPipelines.block(
				new RenderPipelines.BlockParameters(BlockRenderPipelineVariant.TRANSLUCENT, null)
		);
		CompiledRenderPipeline compiledCutout = RenderSystem.getCompiledPipeline(
				cutoutPipe,
				RenderPassLayouts.COLOR_DEPTH.subpass(0)
		);
		CompiledRenderPipeline compiledTrans = RenderSystem.getCompiledPipeline(
				transPipe,
				RenderPassLayouts.COLOR_DEPTH.subpass(0)
		);
		GpuBuffer globals = RenderSystem.getGlobalSettingsUniform();
		RenderSystem.AutoStorageIndexBuffer quadIndices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);

		GpuBuffer solidVbo = null;
		try {
			int solidQuadCount = mesh.solidQuadCount();
			if (solidQuadCount > 0) {
				solidVbo = device.createBuffer(
						() -> "anvil_region_solid_vbo",
						GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
						mesh.solidVertices().duplicate()
				);
			}

			// Clear once at start; each panel renders into its own viewport/scissor region.
			encoder.clearColorAndDepthTextures(target.getColorTexture(), CLEAR_COLOR, target.getDepthTexture(), 0.0);

			int transQuadCount = mesh.translucentQuads().size();
			for (PanelSpec panel : panels) {
				uploadMatrix(encoder, projectionUbo, panel.proj);
				uploadDynamicTransforms(encoder, dynamicTransformsUbo, panel.view);

				GpuBuffer transVbo = null;
				try {
					if (transQuadCount > 0) {
						ByteBuffer transBuf = mesh.sortedTranslucentVertices(panel.eye.x, panel.eye.y, panel.eye.z);
						transVbo = device.createBuffer(
								() -> "anvil_region_trans_vbo",
								GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
								transBuf
						);
					}

					// Open one self-contained RenderPass per panel (Reverse-Z depth preserved per scissor).
					int glY = targetHeight - panel.oy - panel.h;
					try (RenderPass pass = encoder.createRenderPass(
							() -> "anvil_region_offscreen",
							RenderPassLayouts.COLOR_DEPTH,
							target.getColorTextureView(),
							Optional.empty(),
							target.getDepthTextureView(),
							OptionalDouble.empty()
					)) {
						pass.setViewport(panel.ox, glY, panel.w, panel.h);
						pass.enableScissor(panel.ox, glY, panel.w, panel.h);
						pass.setUniform("Projection", projectionUbo);
						pass.setUniform("DynamicTransforms", dynamicTransformsUbo);
						pass.setUniform("Fog", fogUbo);
						pass.setUniform("Sampler0", atlasView, atlasSampler);
						pass.setUniform("Sampler2", lightmapView, lightmapSampler);
						if (globals != null) {
							pass.setUniform("Globals", globals);
						}

						if (solidVbo != null && solidQuadCount > 0) {
							int idxCount = solidQuadCount * 6;
							pass.setPipeline(compiledCutout);
							pass.setVertexBuffer(0, solidVbo.slice());
							pass.setIndexBuffer(quadIndices.getBuffer(idxCount), quadIndices.type());
							pass.drawIndexed(idxCount, 1, 0, 0, 0);
						}
						if (transVbo != null && transQuadCount > 0) {
							int idxCount = transQuadCount * 6;
							pass.setPipeline(compiledTrans);
							pass.setVertexBuffer(0, transVbo.slice());
							pass.setIndexBuffer(quadIndices.getBuffer(idxCount), quadIndices.type());
							pass.drawIndexed(idxCount, 1, 0, 0, 0);
						}
						pass.disableScissor();
					}
				} finally {
					if (transVbo != null) {
						transVbo.close();
					}
				}
			}

			Screenshot.takeScreenshot(target, nativeImage -> {
				try (NativeImage img = nativeImage) {
					int w = Math.min(targetWidth, img.getWidth());
					int h = Math.min(targetHeight, img.getHeight());
					BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
					Graphics2D bg = out.createGraphics();
					try {
						bg.setColor(BG_COLOR);
						bg.fillRect(0, 0, w, h);
					} finally {
						bg.dispose();
					}
					for (int y = 0; y < h; y++) {
						for (int x = 0; x < w; x++) {
							out.setRGB(x, y, img.getPixel(x, y) & 0x00FFFFFF);
						}
					}
					future.complete(finisher.apply(out));
				} catch (Throwable t) {
					future.completeExceptionally(t);
				}
			});
		} catch (Throwable t) {
			future.completeExceptionally(t);
		} finally {
			if (solidVbo != null) {
				solidVbo.close();
			}
		}
	}

	public static void close() {
		TextureTarget t = target;
		target = null;
		if (t != null) {
			t.destroyBuffers();
		}
		GpuBuffer proj = projectionUbo;
		projectionUbo = null;
		if (proj != null) {
			proj.close();
		}
		GpuBuffer dyn = dynamicTransformsUbo;
		dynamicTransformsUbo = null;
		if (dyn != null) {
			dyn.close();
		}
		GpuBuffer fog = fogUbo;
		fogUbo = null;
		if (fog != null) {
			fog.close();
		}
		GpuTextureView view = whiteLightmapView;
		whiteLightmapView = null;
		if (view != null) {
			view.close();
		}
		GpuTexture tex = whiteLightmap;
		whiteLightmap = null;
		if (tex != null) {
			tex.close();
		}
	}

	private static void ensureResources(int width, int height) {
		if (width <= 0 || height <= 0) {
			throw new IllegalArgumentException("Render target dimensions must be positive: " + width + "x" + height);
		}
		try {
			if (target == null) {
				target = new TextureTarget("anvil_region_target", width, height, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
			} else if (target.width != width || target.height != height) {
				target.resize(width, height);
			}
			GpuDevice device = RenderSystem.getDevice();
			if (projectionUbo == null) {
				projectionUbo = device.createBuffer(
						() -> "anvil_region_proj",
						GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
						PROJECTION_UBO_SIZE
				);
			}
			if (dynamicTransformsUbo == null) {
				dynamicTransformsUbo = device.createBuffer(
						() -> "anvil_region_transforms",
						GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
						DYNAMIC_TRANSFORMS_UBO_SIZE
				);
			}
			if (fogUbo == null) {
				fogUbo = device.createBuffer(
						() -> "anvil_region_fog",
						GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_COPY_DST,
						FOG_UBO_SIZE
				);
			}
			if (whiteLightmap == null) {
				whiteLightmap = device.createTexture(
						() -> "anvil_region_white_lightmap",
						GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
						GpuFormat.RGBA8_UNORM,
						1,
						1,
						1,
						1
				);
				whiteLightmapView = device.createTextureView(whiteLightmap);
				ByteBuffer pixel = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder());
				pixel.put((byte) 255).put((byte) 255).put((byte) 255).put((byte) 255).flip();
				device.createCommandEncoder().writeToTexture(whiteLightmap, pixel, 0, 0, 0, 0, 1, 1);
			}
		} catch (Throwable t) {
			close();
			throw t;
		}
	}

	private static void uploadMatrix(CommandEncoder encoder, GpuBuffer ubo, Matrix4f matrix) {
		ByteBuffer buf = ByteBuffer.allocateDirect(PROJECTION_UBO_SIZE).order(ByteOrder.nativeOrder());
		matrix.get(0, buf);
		encoder.writeToBuffer(ubo.slice(), buf);
	}

	private static void uploadDynamicTransforms(CommandEncoder encoder, GpuBuffer ubo, Matrix4f modelView) {
		ByteBuffer buf = ByteBuffer.allocateDirect(DYNAMIC_TRANSFORMS_UBO_SIZE).order(ByteOrder.nativeOrder());
		modelView.get(0, buf);
		new Matrix4f().identity().get(64, buf);
		buf.position(128);
		buf.putFloat(1.0f).putFloat(1.0f).putFloat(1.0f).putFloat(1.0f); // ColorModulator
		buf.putFloat(0.0f).putFloat(0.0f).putFloat(0.0f).putFloat(0.0f); // ModelOffset + pad
		buf.flip();
		encoder.writeToBuffer(ubo.slice(), buf);
	}

	private static void uploadZeroFog(CommandEncoder encoder, GpuBuffer ubo) {
		ByteBuffer buf = ByteBuffer.allocateDirect(FOG_UBO_SIZE).order(ByteOrder.nativeOrder());
		buf.putFloat(0.0f).putFloat(0.0f).putFloat(0.0f).putFloat(0.0f); // FogColor (alpha 0)
		buf.putFloat(1_000_000.0f); // FogEnvironmentalStart
		buf.putFloat(1_000_001.0f); // FogEnvironmentalEnd
		buf.putFloat(1_000_000.0f); // FogRenderDistanceStart
		buf.putFloat(1_000_001.0f); // FogRenderDistanceEnd
		buf.putFloat(1_000_000.0f); // FogSkyEnd
		buf.putFloat(1_000_000.0f); // FogCloudsEnd
		buf.putFloat(0.0f).putFloat(0.0f); // pad
		buf.flip();
		encoder.writeToBuffer(ubo.slice(), buf);
	}

	private static void drawHighlightWireframes(
			Graphics2D g,
			Matrix4f proj,
			Matrix4f view,
			int originX,
			int originY,
			int originZ,
			int width,
			int height,
			List<RegionRenderer.HighlightBox> highlights
	) {
		if (highlights == null || highlights.isEmpty()) {
			return;
		}
		Matrix4f mvp = new Matrix4f(proj).mul(view);
		Stroke prev = g.getStroke();
		g.setStroke(new BasicStroke(2.0f));
		g.setColor(HIGHLIGHT_COLOR);
		final float nearW = 1e-4f;
		Vector4f[] clip = new Vector4f[8];
		for (int i = 0; i < 8; i++) {
			clip[i] = new Vector4f();
		}
		for (RegionRenderer.HighlightBox hb : highlights) {
			float x0 = hb.minX() - originX;
			float y0 = hb.minY() - originY;
			float z0 = hb.minZ() - originZ;
			float x1 = hb.maxX() + 1 - originX;
			float y1 = hb.maxY() + 1 - originY;
			float z1 = hb.maxZ() + 1 - originZ;
			float[][] pts = {
				{x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}, {x0, y0, z1},
				{x0, y1, z0}, {x1, y1, z0}, {x1, y1, z1}, {x0, y1, z1}
			};
			for (int i = 0; i < 8; i++) {
				mvp.transform(clip[i].set(pts[i][0], pts[i][1], pts[i][2], 1.0f));
			}
			for (int[] edge : BOX_EDGES) {
				Vector4f a = clip[edge[0]];
				Vector4f b = clip[edge[1]];
				boolean aBehind = a.w <= nearW;
				boolean bBehind = b.w <= nearW;
				if (aBehind && bBehind) {
					continue;
				}
				float ax = a.x;
				float ay = a.y;
				float aw = a.w;
				float bx = b.x;
				float by = b.y;
				float bw = b.w;
				if (aBehind) {
					float t = (nearW - aw) / (bw - aw);
					ax += t * (bx - ax);
					ay += t * (by - ay);
					aw = nearW;
				} else if (bBehind) {
					float t = (nearW - bw) / (aw - bw);
					bx += t * (ax - bx);
					by += t * (ay - by);
					bw = nearW;
				}
				int xA = Math.round(((ax / aw) * 0.5f + 0.5f) * width);
				int yA = Math.round((1.0f - ((ay / aw) * 0.5f + 0.5f)) * height);
				int xB = Math.round(((bx / bw) * 0.5f + 0.5f) * width);
				int yB = Math.round((1.0f - ((by / bw) * 0.5f + 0.5f)) * height);
				g.drawLine(xA, yA, xB, yB);
			}
		}
		g.setStroke(prev);
	}

	private static void drawYRuler(Graphics2D g, Matrix4f proj, Matrix4f view, int originY, int sizeY, int panelH) {
		Matrix4f mvp = new Matrix4f(proj).mul(view);
		Vector4f p = new Vector4f();
		g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 9));
		g.setColor(new Color(220, 226, 236));
		for (int dy = 0; dy < sizeY; dy++) {
			int worldY = originY + dy;
			if (dy != 0 && dy != sizeY - 1 && worldY % 2 != 0) {
				continue;
			}
			mvp.transform(p.set(0.0f, dy + 0.5f, 0.0f, 1.0f));
			if (p.w <= 1e-4f) {
				continue;
			}
			float ndcY = p.y / p.w;
			int py = Math.round((1.0f - (ndcY * 0.5f + 0.5f)) * panelH);
			g.drawString(String.valueOf(worldY), 8, Math.max(30, Math.min(panelH - 6, py)));
		}
	}

	private static void drawAxisLegend(Graphics2D g, int x, int y) {
		g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 10));
		g.setColor(new Color(0xFF5555));
		g.drawString("+X(E)", x, y);
		g.setColor(new Color(0x55FF55));
		g.drawString("+Y(Up)", x + 38, y);
		g.setColor(new Color(0x55AAFF));
		g.drawString("+Z(S)", x + 84, y);
	}

	private static void drawLabelPill(Graphics2D g, int ox, int oy, String label) {
		g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
		int labelW = g.getFontMetrics().stringWidth(label) + 12;
		g.setColor(LABEL_BG);
		g.fillRoundRect(ox + 8, oy + 8, labelW, 20, 6, 6);
		g.setColor(Color.WHITE);
		g.drawString(label, ox + 14, oy + 22);
	}

	private static byte[] encodeJpeg(BufferedImage image) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
		try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
			writer.setOutput(ios);
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(JPEG_QUALITY);
			writer.write(null, new IIOImage(image, null, null), param);
		} finally {
			writer.dispose();
		}
		return out.toByteArray();
	}

	private record PanelSpec(
			int ox,
			int oy,
			int w,
			int h,
			Matrix4f proj,
			Matrix4f view,
			Vector3f eye,
			String label,
			boolean drawLegend,
			boolean drawYRuler
	) {}
}
