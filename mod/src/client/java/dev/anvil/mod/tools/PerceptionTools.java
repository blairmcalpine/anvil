package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.NativeImage;

import dev.anvil.core.message.ContentBlock;
import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.GameThreadBridge;
import dev.anvil.mod.builder.BuildQa;
import dev.anvil.mod.builder.GroundStats;
import dev.anvil.mod.builder.RegionRenderer;
import dev.anvil.mod.render.RegionGpuRenderer;
import dev.anvil.mod.render.RegionSnapshot;
import dev.anvil.mod.ui.AnvilScreen;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

import static dev.anvil.mod.tools.ToolSupport.checkedBoxVolume;
import static dev.anvil.mod.tools.ToolSupport.objectSchema;
import static dev.anvil.mod.tools.ToolSupport.optionalInt;
import static dev.anvil.mod.tools.ToolSupport.optionalString;
import static dev.anvil.mod.tools.ToolSupport.property;
import static dev.anvil.mod.tools.ToolSupport.requireFiniteDouble;
import static dev.anvil.mod.tools.ToolSupport.requireInt;
import static dev.anvil.mod.tools.ToolSupport.round2;
import static dev.anvil.mod.tools.ToolSupport.shortId;

/**
 * Read-only perception tools giving the LLM direct, lossless views of the Minecraft world:
 * <ul>
 *   <li>{@code capture_screenshot} — real rendered frame from the player's camera (multimodal image)</li>
 *   <li>{@code read_region} — lossless palette-encoded 3D volume read with exact block IDs and states</li>
 *   <li>{@code get_player_state}, {@code get_target_info}, {@code get_block_at},
 *       {@code scan_nearby_blocks}, {@code scan_nearby_entities}, {@code get_inventory}</li>
 * </ul>
 */
final class PerceptionTools {

	private static final Logger LOG = Logger.getLogger(PerceptionTools.class.getName());
	private static final Set<String> WARNED_GPU_FALLBACKS = ConcurrentHashMap.newKeySet();

	private static final int MIN_SCAN_RADIUS = 1;
	private static final int MAX_SCAN_RADIUS = 6;
	private static final int DEFAULT_SCAN_RADIUS = 3;
	private static final int MAX_SCAN_RESULTS = 120;

	private static final int MAX_REGION_VOLUME = 4_096;
	private static final int MAX_RENDER_VOLUME = 24_576;
	private static final int MAX_GROUND_FOOTPRINT = 4_096;
	private static final int MAX_GROUND_HEIGHTMAP_AREA = 256;
	private static final int DEFAULT_GROUND_Y_RANGE = 24;
	private static final int MAX_SKIRT = 6;

	private static final int MIN_CAMERA_DIM = 320;
	private static final int MAX_CAMERA_DIM = 1_280;
	private static final int DEFAULT_CAMERA_WIDTH = 800;
	private static final int DEFAULT_CAMERA_HEIGHT = 600;
	private static final double MIN_CAMERA_FOV = 25.0;
	private static final double MAX_CAMERA_FOV = 100.0;
	private static final double DEFAULT_CAMERA_FOV = 55.0;

	private static final int MIN_SCREENSHOT_WIDTH = 320;
	private static final int MAX_SCREENSHOT_WIDTH = 1_920;
	private static final int DEFAULT_SCREENSHOT_WIDTH = 1_024;
	private static final float JPEG_QUALITY = 0.82f;
	private static final long SCREENSHOT_TIMEOUT_SECONDS = 5;

	private static final int MIN_ENTITY_RADIUS = 1;
	private static final int MAX_ENTITY_RADIUS = 32;
	private static final int DEFAULT_ENTITY_RADIUS = 16;
	private static final int MAX_ENTITY_RESULTS = 25;

	private PerceptionTools() {}

	static void registerAll(ToolRegistry registry) {
		registry
				.register(findGroundTool())
				.register(renderCameraTool())
				.register(renderRegionTool())
				.register(checkBuildTool())
				.register(captureScreenshotTool())
				.register(readRegionTool())
				.register(getPlayerStateTool())
				.register(getTargetInfoTool())
				.register(getBlockAtTool())
				.register(scanNearbyBlocksTool())
				.register(scanNearbyEntitiesTool())
				.register(getInventoryTool());
	}

	private static Tool findGroundTool() {
		return new Tool() {
			@Override
			public String name() {
				return "find_ground";
			}

			@Override
			public String description() {
				return "Scan the surface across an inclusive XZ footprint [x1..x2, z1..z2] (max area 4096) "
						+ "to find the real solid ground (skipping air, fluids, leaves, grass, flowers, and snow layers). "
						+ "Returns min/max/median/mode surface Y, slope, isFlat, sampleCount, and a compact "
						+ "heightmap grid when area <= 256. Use modeSurfaceY as floorY for flush grounding.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x1", property("integer", "First corner X."));
				props.add("z1", property("integer", "First corner Z."));
				props.add("x2", property("integer", "Opposite corner X."));
				props.add("z2", property("integer", "Opposite corner Z."));
				props.add("minY", property("integer", "Optional lower Y search bound (default player Y - 24)."));
				props.add("maxY", property("integer", "Optional upper Y search bound (default player Y + 24)."));
				return objectSchema(props, "x1", "z1", "x2", "z2");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int minX = Math.min(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int maxX = Math.max(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int minZ = Math.min(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				int maxZ = Math.max(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				long sizeX = (long) maxX - minX + 1;
				long sizeZ = (long) maxZ - minZ + 1;
				long area = sizeX * sizeZ;
				if (sizeX > MAX_GROUND_FOOTPRINT || sizeZ > MAX_GROUND_FOOTPRINT || area > MAX_GROUND_FOOTPRINT) {
					return ToolResult.error(
							"Footprint area " + area + " exceeds max " + MAX_GROUND_FOOTPRINT + "."
					);
				}

				Integer requestedMinY = optionalNullableInt(arguments, "minY");
				Integer requestedMaxY = optionalNullableInt(arguments, "maxY");

				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					Level level = client.level;
					if (p == null || level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					requireLoadedChunks(level, minX, minZ, maxX, maxZ);

					int worldMinY = level.getMinY();
					int worldMaxY = level.getMaxY() - 1;
					int playerY = p.getBlockY();
					int rawMinY = requestedMinY != null ? requestedMinY : playerY - DEFAULT_GROUND_Y_RANGE;
					int rawMaxY = requestedMaxY != null ? requestedMaxY : playerY + DEFAULT_GROUND_Y_RANGE;
					int searchMinY = Math.max(worldMinY, Math.min(worldMaxY, Math.min(rawMinY, rawMaxY)));
					int searchMaxY = Math.max(worldMinY, Math.min(worldMaxY, Math.max(rawMinY, rawMaxY)));

					boolean includeHeightmap = area <= MAX_GROUND_HEIGHTMAP_AREA;
					JsonArray heightmap = includeHeightmap ? new JsonArray() : null;
					int[] samples = new int[(int) area];
					int sampleCount = 0;
					BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

					for (int z = minZ; z <= maxZ; z++) {
						if (context.isCancelled()) {
							return ToolResult.error("Ground scan cancelled.");
						}
						JsonArray row = includeHeightmap ? new JsonArray() : null;
						for (int x = minX; x <= maxX; x++) {
							Integer foundY = null;
							for (int y = searchMaxY; y >= searchMinY; y--) {
								cursor.set(x, y, z);
								BlockState state = level.getBlockState(cursor);
								if (state.isAir()
										|| !state.getFluidState().isEmpty()
										|| state.getCollisionShape(level, cursor).isEmpty()
										|| GroundStats.isNonGroundBlock(blockId(state))) {
									continue;
								}
								foundY = y;
								break;
							}
							if (foundY != null) {
								samples[sampleCount++] = foundY;
							}
							if (row != null) {
								if (foundY != null) {
									row.add(foundY);
								} else {
									row.add(JsonNull.INSTANCE);
								}
							}
						}
						if (heightmap != null) {
							heightmap.add(row);
						}
					}

					int[] valid = java.util.Arrays.copyOf(samples, sampleCount);
					GroundStats.Summary summary = GroundStats.compute(valid);

					JsonObject out = new JsonObject();
					out.addProperty("minX", minX);
					out.addProperty("minZ", minZ);
					out.addProperty("maxX", maxX);
					out.addProperty("maxZ", maxZ);
					out.addProperty("area", area);
					out.addProperty("searchMinY", searchMinY);
					out.addProperty("searchMaxY", searchMaxY);
					out.addProperty("sampleCount", sampleCount);
					if (summary != null) {
						out.addProperty("minSurfaceY", summary.minSurfaceY());
						out.addProperty("maxSurfaceY", summary.maxSurfaceY());
						out.addProperty("medianSurfaceY", summary.medianSurfaceY());
						out.addProperty("modeSurfaceY", summary.modeSurfaceY());
						out.addProperty("slope", summary.slope());
						out.addProperty("isFlat", summary.isFlat());
					}
					if (heightmap != null) {
						out.add("heightmap", heightmap);
					}
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool renderCameraTool() {
		return new Tool() {
			@Override
			public String name() {
				return "render_camera";
			}

			@Override
			public String description() {
				return "Render a perspective free-camera JPEG view of ANY loaded region [x1..x2, y1..y2, z1..z2] "
						+ "(max 24576 blocks) from an arbitrary camera position (camX, camY, camZ) looking at "
						+ "(lookX, lookY, lookZ). Supports optional 'fov' (25..100, default 55), 'width'/'height' "
						+ "(320..1280, default 800x600), 'cutY', 'hide' globs, and 'highlight' boxes.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x1", property("integer", "First region corner X."));
				props.add("y1", property("integer", "First region corner Y."));
				props.add("z1", property("integer", "First region corner Z."));
				props.add("x2", property("integer", "Opposite region corner X."));
				props.add("y2", property("integer", "Opposite region corner Y."));
				props.add("z2", property("integer", "Opposite region corner Z."));
				props.add("camX", property("number", "Camera world X coordinate."));
				props.add("camY", property("number", "Camera world Y coordinate."));
				props.add("camZ", property("number", "Camera world Z coordinate."));
				props.add("lookX", property("number", "Look-at target world X coordinate."));
				props.add("lookY", property("number", "Look-at target world Y coordinate."));
				props.add("lookZ", property("number", "Look-at target world Z coordinate."));
				props.add("fov", property("number", "Vertical field of view in degrees (25..100, default 55)."));
				props.add("width", property("integer", "Image width in pixels (320..1280, default 800)."));
				props.add("height", property("integer", "Image height in pixels (320..1280, default 600)."));
				props.add("cutY", property("integer", "Optional max Y cutaway height to inspect interiors."));
				props.add("lighting", property("string", "Lighting mode: 'inspection' (default, bright neutral) or 'world' (captured block/sky light)."));
				JsonObject hideArr = new JsonObject();
				hideArr.addProperty("type", "array");
				hideArr.add("items", property("string", "Block glob to hide (e.g. '*_leaves')."));
				props.add("hide", hideArr);
				props.add("highlight", highlightArraySchema());
				return objectSchema(
						props,
						"x1", "y1", "z1", "x2", "y2", "z2",
						"camX", "camY", "camZ", "lookX", "lookY", "lookZ"
				);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int minX = Math.min(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int maxX = Math.max(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int minY = Math.min(requireInt(arguments, "y1"), requireInt(arguments, "y2"));
				int maxY = Math.max(requireInt(arguments, "y1"), requireInt(arguments, "y2"));
				int minZ = Math.min(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				int maxZ = Math.max(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				long volume = checkedBoxVolume(minX, minY, minZ, maxX, maxY, maxZ, MAX_RENDER_VOLUME);

				double camX = requireFiniteDouble(arguments, "camX");
				double camY = requireFiniteDouble(arguments, "camY");
				double camZ = requireFiniteDouble(arguments, "camZ");
				double lookX = requireFiniteDouble(arguments, "lookX");
				double lookY = requireFiniteDouble(arguments, "lookY");
				double lookZ = requireFiniteDouble(arguments, "lookZ");
				double fov = optionalDouble(arguments, "fov", DEFAULT_CAMERA_FOV, MIN_CAMERA_FOV, MAX_CAMERA_FOV);
				int width = optionalInt(arguments, "width", DEFAULT_CAMERA_WIDTH, MIN_CAMERA_DIM, MAX_CAMERA_DIM);
				int height = optionalInt(arguments, "height", DEFAULT_CAMERA_HEIGHT, MIN_CAMERA_DIM, MAX_CAMERA_DIM);
				Integer cutY = optionalNullableInt(arguments, "cutY");
				String lighting = optionalString(arguments, "lighting", "inspection");

				CapturedRegion captured = captureRegion(minX, minY, minZ, maxX, maxY, maxZ, volume, context);
				if (captured == null) {
					return ToolResult.error("Player is not currently in a world.");
				}

				List<String> hideGlobs = parseHideGlobs(arguments);
				List<RegionRenderer.HighlightBox> highlights = parseHighlights(arguments);
				try {
					RegionRenderer.CameraOptions camOpts = new RegionRenderer.CameraOptions(
							camX, camY, camZ,
							lookX, lookY, lookZ,
							fov, width, height,
							cutY, hideGlobs, highlights
					);
					RegionRenderer.RenderedImage rendered = null;
					String rendererKind = "software";
					if (captured.snapshot != null) {
						try {
							rendered = RegionGpuRenderer.renderCameraView(
									Minecraft.getInstance(),
									captured.snapshot,
									camOpts,
									lighting
							);
							rendererKind = "gpu";
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							return ToolResult.error("Render interrupted.");
						} catch (Throwable t) {
							logGpuFallback(t);
						}
					}
					if (rendered == null) {
						rendered = RegionRenderer.renderCameraView(captured.requireData(), camOpts);
					}
					JsonObject meta = new JsonObject();
					meta.addProperty("renderer", rendererKind);
					JsonArray camPos = new JsonArray();
					camPos.add(round2(camX));
					camPos.add(round2(camY));
					camPos.add(round2(camZ));
					meta.add("camPos", camPos);
					JsonArray lookAt = new JsonArray();
					lookAt.add(round2(lookX));
					lookAt.add(round2(lookY));
					lookAt.add(round2(lookZ));
					meta.add("lookAt", lookAt);
					meta.addProperty("fov", round2(camOpts.fovDeg()));
					meta.addProperty("width", rendered.width());
					meta.addProperty("height", rendered.height());
					JsonObject bounds = new JsonObject();
					bounds.addProperty("min", minX + "," + minY + "," + minZ);
					bounds.addProperty("max", maxX + "," + maxY + "," + maxZ);
					meta.add("bounds", bounds);
					meta.addProperty("nonAirBlocks", rendered.nonAirBlocks());
					meta.addProperty("bytes", rendered.rawByteCount());
					return ToolResult.okWithImages(
							"Rendered camera view: " + meta,
							List.of(new ContentBlock.Image("image/jpeg", rendered.base64()))
					);
				} catch (IOException e) {
					return ToolResult.error("Failed to render camera view: " + e.getMessage());
				}
			}
		};
	}

	private static Tool renderRegionTool() {
		return new Tool() {
			@Override
			public String name() {
				return "render_region";
			}

			@Override
			public String description() {
				return "Render a labeled 2x2 contact sheet of ANY loaded region [x1..x2, y1..y2, z1..z2] "
						+ "(max 24576 blocks), independent of where the player is looking. "
						+ "Presets: 'overview' (default: SE iso, NW iso, Top Plan, South Elevation), "
						+ "'elevations' (N/E/S/W straight-on ortho with Y-rulers), 'corners' (4 iso angles). "
						+ "Supports optional 'cutY', 'skirt' (0..6 surrounding terrain pad), 'hide' glob array "
						+ "(e.g. ['*_leaves','water']), and 'highlight' boxes ([{x1,y1,z1,x2,y2,z2}]).";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x1", property("integer", "First corner X."));
				props.add("y1", property("integer", "First corner Y."));
				props.add("z1", property("integer", "First corner Z."));
				props.add("x2", property("integer", "Opposite corner X."));
				props.add("y2", property("integer", "Opposite corner Y."));
				props.add("z2", property("integer", "Opposite corner Z."));
				props.add("cutY", property("integer", "Optional max Y cutaway height to inspect interiors."));
				props.add("skirt", property("integer", "Optional terrain skirt padding around X/Z (0..6, default 0) and down by min(2, skirt)."));
				props.add("preset", property("string", "View preset: 'overview' (default), 'elevations', or 'corners'."));
				props.add("lighting", property("string", "Lighting mode: 'inspection' (default, bright neutral) or 'world' (captured block/sky light)."));
				JsonObject hideArr = new JsonObject();
				hideArr.addProperty("type", "array");
				hideArr.add("items", property("string", "Block glob to hide (e.g. '*_leaves')."));
				props.add("hide", hideArr);
				props.add("highlight", highlightArraySchema());
				return objectSchema(props, "x1", "y1", "z1", "x2", "y2", "z2");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int minX = Math.min(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int maxX = Math.max(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int minY = Math.min(requireInt(arguments, "y1"), requireInt(arguments, "y2"));
				int maxY = Math.max(requireInt(arguments, "y1"), requireInt(arguments, "y2"));
				int minZ = Math.min(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				int maxZ = Math.max(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				Integer cutY = optionalNullableInt(arguments, "cutY");
				int requestedSkirt = optionalInt(arguments, "skirt", 0, 0, MAX_SKIRT);

				// Validate base box first.
				checkedBoxVolume(minX, minY, minZ, maxX, maxY, maxZ, MAX_RENDER_VOLUME);

				CapturedRegion captured = GameThreadBridge.call(client -> {
					Level level = client.level;
					if (level == null) {
						return null;
					}
					int worldMinY = level.getMinY();
					int worldMaxY = level.getMaxY() - 1;
					int effMinX = minX;
					int effMaxX = maxX;
					int effMinY = Math.max(worldMinY, Math.min(worldMaxY, minY));
					int effMaxY = Math.max(worldMinY, Math.min(worldMaxY, maxY));
					int effMinZ = minZ;
					int effMaxZ = maxZ;

					// Fit the largest skirt <= requestedSkirt within volume cap, level bounds, and loaded chunks.
					for (int s = requestedSkirt; s >= 0; s--) {
						long candMinXL = (long) minX - s;
						long candMaxXL = (long) maxX + s;
						long candMinZL = (long) minZ - s;
						long candMaxZL = (long) maxZ + s;
						if (candMinXL < Integer.MIN_VALUE || candMaxXL > Integer.MAX_VALUE
								|| candMinZL < Integer.MIN_VALUE || candMaxZL > Integer.MAX_VALUE) {
							continue;
						}
						int candMinX = (int) candMinXL;
						int candMaxX = (int) candMaxXL;
						int candMinZ = (int) candMinZL;
						int candMaxZ = (int) candMaxZL;
						int candMinY = Math.max(worldMinY, minY - Math.min(2, s));
						int candMaxY = Math.max(worldMinY, Math.min(worldMaxY, maxY));
						long sx = (long) candMaxX - candMinX + 1;
						long sy = (long) candMaxY - candMinY + 1;
						long sz = (long) candMaxZ - candMinZ + 1;
						if (sx > 0 && sy > 0 && sz > 0 && sx * sy <= MAX_RENDER_VOLUME && sx * sy * sz <= MAX_RENDER_VOLUME
								&& (s == 0 || hasLoadedChunks(level, candMinX, candMinZ, candMaxX, candMaxZ))) {
							effMinX = candMinX;
							effMaxX = candMaxX;
							effMinY = candMinY;
							effMaxY = candMaxY;
							effMinZ = candMinZ;
							effMaxZ = candMaxZ;
							break;
						}
					}

					long volume = (long) (effMaxX - effMinX + 1)
							* (effMaxY - effMinY + 1)
							* (effMaxZ - effMinZ + 1);
					requireLoadedChunks(level, effMinX, effMinZ, effMaxX, effMaxZ);
					if (context.isCancelled()) {
						throw new IllegalArgumentException("Render cancelled.");
					}
					if (level instanceof ClientLevel clientLevel) {
						return new CapturedRegion(
								null,
								RegionSnapshot.capture(clientLevel, effMinX, effMinY, effMinZ, effMaxX, effMaxY, effMaxZ)
						);
					}
					return new CapturedRegion(
							readRegionDataFromLevel(level, effMinX, effMinY, effMinZ, effMaxX, effMaxY, effMaxZ, volume, context),
							null
					);
				});

				if (captured == null) {
					return ToolResult.error("Player is not currently in a world.");
				}

				String preset = optionalString(arguments, "preset", "overview");
				String lighting = optionalString(arguments, "lighting", "inspection");
				List<String> hideGlobs = parseHideGlobs(arguments);
				List<RegionRenderer.HighlightBox> highlights = parseHighlights(arguments);

				try {
					RegionRenderer.RenderOptions opts = new RegionRenderer.RenderOptions(cutY, preset, hideGlobs, highlights);
					RegionRenderer.RenderedSheet sheet = null;
					String rendererKind = "software";
					if (captured.snapshot != null) {
						try {
							sheet = RegionGpuRenderer.renderContactSheet(
									Minecraft.getInstance(),
									captured.snapshot,
									opts,
									lighting
							);
							rendererKind = "gpu";
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							return ToolResult.error("Render interrupted.");
						} catch (Throwable t) {
							logGpuFallback(t);
						}
					}
					if (sheet == null) {
						sheet = RegionRenderer.renderContactSheet(captured.requireData(), opts);
					}
					JsonObject meta = new JsonObject();
					meta.addProperty("renderer", rendererKind);
					meta.addProperty("dimensions", sheet.sizeX() + "x" + sheet.sizeY() + "x" + sheet.sizeZ());
					meta.addProperty("preset", preset);
					meta.addProperty("nonAirBlocks", sheet.nonAirBlocks());
					meta.addProperty("bytes", sheet.rawByteCount());
					JsonObject top = new JsonObject();
					for (Map.Entry<String, Integer> entry : sheet.topMaterials()) {
						top.addProperty(entry.getKey(), entry.getValue());
					}
					meta.add("topMaterials", top);
					return ToolResult.okWithImages(
							"Rendered 2x2 contact sheet (" + preset + "): " + meta,
							List.of(new ContentBlock.Image("image/jpeg", sheet.base64()))
					);
				} catch (IOException e) {
					return ToolResult.error("Failed to render region: " + e.getMessage());
				}
			}
		};
	}

	private static Tool checkBuildTool() {
		return new Tool() {
			@Override
			public String name() {
				return "check_build";
			}

			@Override
			public String description() {
				return "Run deterministic structural QA on a loaded region [x1..x2, y1..y2, z1..z2] "
						+ "(max 24576 blocks). Reports floating components (with span fraction), unsupported "
						+ "torches/lanterns/doors/carpets, base grounding gaps, and dark spawnable interior cells "
						+ "with exact (x, y, z) coordinates.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x1", property("integer", "First corner X."));
				props.add("y1", property("integer", "First corner Y."));
				props.add("z1", property("integer", "First corner Z."));
				props.add("x2", property("integer", "Opposite corner X."));
				props.add("y2", property("integer", "Opposite corner Y."));
				props.add("z2", property("integer", "Opposite corner Z."));
				return objectSchema(props, "x1", "y1", "z1", "x2", "y2", "z2");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int minX = Math.min(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int maxX = Math.max(requireInt(arguments, "x1"), requireInt(arguments, "x2"));
				int minY = Math.min(requireInt(arguments, "y1"), requireInt(arguments, "y2"));
				int maxY = Math.max(requireInt(arguments, "y1"), requireInt(arguments, "y2"));
				int minZ = Math.min(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				int maxZ = Math.max(requireInt(arguments, "z1"), requireInt(arguments, "z2"));
				long volume = checkedBoxVolume(minX, minY, minZ, maxX, maxY, maxZ, MAX_RENDER_VOLUME);

				BuildQa.QaRegion region = GameThreadBridge.call(client -> {
					Level level = client.level;
					if (level == null) {
						return null;
					}
					for (int cx = minX >> 4; cx <= (maxX >> 4); cx++) {
						for (int cz = minZ >> 4; cz <= (maxZ >> 4); cz++) {
							if (!level.hasChunk(cx, cz)) {
								throw new IllegalArgumentException("Chunk (" + cx + ", " + cz + ") is not loaded.");
							}
						}
					}
					Map<String, Integer> paletteMap = new LinkedHashMap<>();
					List<String> palette = new ArrayList<>();
					int[] voxels = new int[(int) volume];
					byte[] blockLight = new byte[(int) volume];
					byte[] skyLight = new byte[(int) volume];
					BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
					int idx = 0;
					for (int y = minY; y <= maxY; y++) {
						for (int z = minZ; z <= maxZ; z++) {
							for (int x = minX; x <= maxX; x++) {
								cursor.set(x, y, z);
								String sig = exactStateSignature(level.getBlockState(cursor));
								Integer pIdx = paletteMap.get(sig);
								if (pIdx == null) {
									pIdx = palette.size();
									paletteMap.put(sig, pIdx);
									palette.add(sig);
								}
								voxels[idx] = pIdx;
								blockLight[idx] = (byte) level.getBrightness(LightLayer.BLOCK, cursor);
								skyLight[idx] = (byte) level.getBrightness(LightLayer.SKY, cursor);
								idx++;
							}
						}
					}
					return new BuildQa.QaRegion(
							minX, minY, minZ, maxX, maxY, maxZ,
							palette.toArray(String[]::new), voxels, blockLight, skyLight
					);
				});

				if (region == null) {
					return ToolResult.error("Player is not currently in a world.");
				}
				BuildQa.QaReport report = BuildQa.inspect(region);
				JsonObject out = new JsonObject();
				out.addProperty("hasIssues", report.hasIssues());
				out.addProperty("nonAirBlocks", report.nonAirBlocks());
				out.addProperty("groundingGapsAtBase", report.groundingGapsAtBase());

				JsonArray floatingArr = new JsonArray();
				for (BuildQa.FloatingComponent fc : report.floatingComponents()) {
					JsonObject o = new JsonObject();
					o.addProperty("blocks", fc.blockCount());
					o.addProperty("maxSpanFraction", fc.maxSpanFraction());
					o.addProperty("min", fc.minX() + "," + fc.minY() + "," + fc.minZ());
					o.addProperty("max", fc.maxX() + "," + fc.maxY() + "," + fc.maxZ());
					floatingArr.add(o);
				}
				out.add("floatingComponents", floatingArr);

				JsonArray unsupArr = new JsonArray();
				for (BuildQa.BlockIssue issue : report.unsupportedBlocks()) {
					JsonObject o = new JsonObject();
					o.addProperty("pos", issue.x() + "," + issue.y() + "," + issue.z());
					o.addProperty("block", issue.block());
					o.addProperty("reason", issue.reason());
					unsupArr.add(o);
				}
				out.add("unsupportedBlocks", unsupArr);

				JsonArray darkArr = new JsonArray();
				for (BuildQa.BlockPos3 pos : report.darkInteriorFloors()) {
					darkArr.add(pos.x() + "," + pos.y() + "," + pos.z());
				}
				out.add("darkInteriorFloors", darkArr);
				return ToolResult.ok(out.toString());
			}
		};
	}

	private static Tool captureScreenshotTool() {
		return new Tool() {
			@Override
			public String name() {
				return "capture_screenshot";
			}

			@Override
			public String description() {
				return "Capture the current live rendered frame from the player's Minecraft client "
						+ "as an image attachment. Use this to literally see what is on screen.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add(
						"maxWidth",
						property("integer", "Maximum image width in pixels (320 to 1920, default 1024).")
				);
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int maxWidth = optionalInt(
						arguments,
						"maxWidth",
						DEFAULT_SCREENSHOT_WIDTH,
						MIN_SCREENSHOT_WIDTH,
						MAX_SCREENSHOT_WIDTH
				);

				CompletableFuture<EncodedScreenshot> captured = new CompletableFuture<>();
				Minecraft client = Minecraft.getInstance();
				client.execute(() -> {
					Screen previousScreen = client.gui.screen();
					boolean hidAnvilUi = previousScreen instanceof AnvilScreen;
					if (hidAnvilUi) {
						client.gui.setScreen(null);
					}
					// If we hid AnvilScreen, defer the grab to the next tick so a frame renders without the UI.
					Runnable grab = () -> {
						try {
							Screenshot.takeScreenshot(client.gameRenderer.mainRenderTarget(), image -> {
								try (image) {
									captured.complete(encodeScreenshot(image, maxWidth));
								} catch (Throwable t) {
									captured.completeExceptionally(t);
								} finally {
									if (hidAnvilUi) {
										client.execute(() -> {
											if (client.gui.screen() == null && client.level != null) {
												client.gui.setScreen(previousScreen);
											}
										});
									}
								}
							});
						} catch (Throwable t) {
							if (hidAnvilUi && client.gui.screen() == null && client.level != null) {
								client.gui.setScreen(previousScreen);
							}
							captured.completeExceptionally(t);
						}
					};
					if (hidAnvilUi) {
						client.execute(grab);
					} else {
						grab.run();
					}
				});

				try {
					EncodedScreenshot shot = captured.get(SCREENSHOT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
					JsonObject meta = new JsonObject();
					meta.addProperty("width", shot.width);
					meta.addProperty("height", shot.height);
					meta.addProperty("mimeType", "image/jpeg");
					meta.addProperty("bytes", shot.rawByteCount);
					return ToolResult.okWithImages(
							"Captured screenshot: " + meta,
							List.of(new ContentBlock.Image("image/jpeg", shot.base64))
					);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return ToolResult.error("Screenshot capture interrupted.");
				} catch (Exception e) {
					return ToolResult.error("Failed to capture screenshot: " + e.getMessage());
				}
			}
		};
	}

	private static Tool readRegionTool() {
		return new Tool() {
			@Override
			public String name() {
				return "read_region";
			}

			@Override
			public String description() {
				return "Losslessly read every block in the inclusive box [x1..x2, y1..y2, z1..z2] "
						+ "(max 4096 blocks). Returns a palette of exact block IDs/states and a flat "
						+ "'voxels' array of palette indices in (y, z, x) order.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x1", property("integer", "First corner X."));
				props.add("y1", property("integer", "First corner Y."));
				props.add("z1", property("integer", "First corner Z."));
				props.add("x2", property("integer", "Opposite corner X."));
				props.add("y2", property("integer", "Opposite corner Y."));
				props.add("z2", property("integer", "Opposite corner Z."));
				return objectSchema(props, "x1", "y1", "z1", "x2", "y2", "z2");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int ax = requireInt(arguments, "x1");
				int ay = requireInt(arguments, "y1");
				int az = requireInt(arguments, "z1");
				int bx = requireInt(arguments, "x2");
				int by = requireInt(arguments, "y2");
				int bz = requireInt(arguments, "z2");

				int minX = Math.min(ax, bx);
				int maxX = Math.max(ax, bx);
				int minY = Math.min(ay, by);
				int maxY = Math.max(ay, by);
				int minZ = Math.min(az, bz);
				int maxZ = Math.max(az, bz);

				checkedBoxVolume(minX, minY, minZ, maxX, maxY, maxZ, MAX_REGION_VOLUME);

				return GameThreadBridge.call(client -> {
					Level level = client.level;
					if (level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}

					Map<String, Integer> paletteIndex = new LinkedHashMap<>();
					JsonArray palette = new JsonArray();
					JsonArray voxels = new JsonArray();
					BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

					for (int y = minY; y <= maxY; y++) {
						if (context.isCancelled()) {
							return ToolResult.error("Region read cancelled.");
						}
						for (int z = minZ; z <= maxZ; z++) {
							for (int x = minX; x <= maxX; x++) {
								cursor.set(x, y, z);
								BlockState state = level.getBlockState(cursor);
								String signature = exactStateSignature(state);
								Integer idx = paletteIndex.get(signature);
								if (idx == null) {
									idx = palette.size();
									paletteIndex.put(signature, idx);
									palette.add(signature);
								}
								voxels.add(idx);
							}
						}
					}

					JsonObject out = new JsonObject();
					JsonArray min = new JsonArray();
					min.add(minX);
					min.add(minY);
					min.add(minZ);
					JsonArray max = new JsonArray();
					max.add(maxX);
					max.add(maxY);
					max.add(maxZ);
					out.add("min", min);
					out.add("max", max);
					out.addProperty("order", "y,z,x");
					out.add("palette", palette);
					out.add("voxels", voxels);
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool getPlayerStateTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_player_state";
			}

			@Override
			public String description() {
				return "Get player position, facing direction, health, food, posture, held items, "
						+ "biome, time of day, weather, game mode, dimension, and active status effects.";
			}

			@Override
			public JsonObject parametersSchema() {
				return objectSchema(new JsonObject());
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					Level level = client.level;
					if (p == null || level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					String mode = client.gameMode != null ? client.gameMode.getPlayerMode().getName() : "unknown";
					String biome = level.getBiome(p.getBlockX(), p.getBlockY(), p.getBlockZ())
							.unwrapKey()
							.map(k -> shortId(k.identifier().toString()))
							.orElse("unknown");
					String weather = level.isThundering() ? "thunder" : (level.isRaining() ? "rain" : "clear");
					long dayTime = level.getDefaultClockTime() % 24000L;

					JsonObject out = new JsonObject();
					out.addProperty("x", round2(p.getX()));
					out.addProperty("y", round2(p.getY()));
					out.addProperty("z", round2(p.getZ()));
					out.addProperty("yaw", round2(p.getYRot()));
					out.addProperty("pitch", round2(p.getXRot()));
					out.addProperty("facing", p.getDirection().getName());
					out.addProperty("health", p.getHealth());
					out.addProperty("maxHealth", p.getMaxHealth());
					out.addProperty("food", p.getFoodData().getFoodLevel());
					out.addProperty("onGround", p.onGround());
					out.addProperty("inWater", p.isInWater());
					out.addProperty("sprinting", p.isSprinting());
					out.addProperty("crouching", p.isCrouching());
					out.addProperty("selectedSlot", p.getInventory().getSelectedSlot());
					out.add("mainHand", describeItem(p.getInventory().getSelectedItem()));
					out.add("offHand", describeItem(p.getItemBySlot(EquipmentSlot.OFFHAND)));
					out.addProperty("gameMode", mode);
					out.addProperty("dimension", shortId(level.dimension().identifier().toString()));
					out.addProperty("biome", biome);
					out.addProperty("timeOfDay", dayTime);
					out.addProperty("darkOutside", level.isDarkOutside());
					out.addProperty("weather", weather);

					JsonArray effects = new JsonArray();
					for (MobEffectInstance effect : p.getActiveEffects()) {
						JsonObject eff = new JsonObject();
						String id = effect.getEffect().unwrapKey()
								.map(k -> shortId(k.identifier().toString()))
								.orElse("unknown");
						eff.addProperty("effect", id);
						eff.addProperty("amplifier", effect.getAmplifier());
						eff.addProperty("durationTicks", effect.getDuration());
						effects.add(eff);
					}
					if (!effects.isEmpty()) {
						out.add("statusEffects", effects);
					}
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool getTargetInfoTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_target_info";
			}

			@Override
			public String description() {
				return "Inspect whatever block or entity is currently under the player's crosshair.";
			}

			@Override
			public JsonObject parametersSchema() {
				return objectSchema(new JsonObject());
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					Level level = client.level;
					if (p == null || level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					HitResult hit = client.hitResult;
					JsonObject out = new JsonObject();
					if (hit == null || hit.getType() == HitResult.Type.MISS) {
						out.addProperty("type", "miss");
						return ToolResult.ok(out.toString());
					}
					double distance = p.getEyePosition().distanceTo(hit.getLocation());
					out.addProperty("distance", round2(distance));

					if (hit instanceof BlockHitResult blockHit) {
						BlockPos pos = blockHit.getBlockPos();
						BlockState state = level.getBlockState(pos);
						out.addProperty("type", "block");
						out.addProperty("block", blockId(state));
						out.addProperty("x", pos.getX());
						out.addProperty("y", pos.getY());
						out.addProperty("z", pos.getZ());
						out.addProperty("face", blockHit.getDirection().getName());
						JsonObject props = blockProperties(state);
						if (!props.isEmpty()) {
							out.add("properties", props);
						}
						return ToolResult.ok(out.toString());
					}

					if (hit instanceof EntityHitResult entityHit) {
						Entity e = entityHit.getEntity();
						out.addProperty("type", "entity");
						out.addProperty("entityType", entityTypeId(e));
						out.addProperty("name", e.getName().getString());
						out.addProperty("x", round2(e.getX()));
						out.addProperty("y", round2(e.getY()));
						out.addProperty("z", round2(e.getZ()));
						if (e instanceof LivingEntity living) {
							out.addProperty("health", round2(living.getHealth()));
							out.addProperty("maxHealth", round2(living.getMaxHealth()));
						}
						return ToolResult.ok(out.toString());
					}

					out.addProperty("type", hit.getType().name().toLowerCase(Locale.ROOT));
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool getBlockAtTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_block_at";
			}

			@Override
			public String description() {
				return "Inspect the block at exact integer coordinates (x, y, z), including light levels and state.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("x", property("integer", "Block X coordinate."));
				props.add("y", property("integer", "Block Y coordinate."));
				props.add("z", property("integer", "Block Z coordinate."));
				return objectSchema(props, "x", "y", "z");
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int x = requireInt(arguments, "x");
				int y = requireInt(arguments, "y");
				int z = requireInt(arguments, "z");

				return GameThreadBridge.call(client -> {
					Level level = client.level;
					if (level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					BlockPos pos = new BlockPos(x, y, z);
					BlockState state = level.getBlockState(pos);
					JsonObject out = new JsonObject();
					out.addProperty("x", x);
					out.addProperty("y", y);
					out.addProperty("z", z);
					out.addProperty("block", blockId(state));
					out.addProperty("air", state.isAir());
					out.addProperty("fluid", !state.getFluidState().isEmpty());
					out.addProperty("replaceable", state.canBeReplaced());
					out.addProperty("solid", !state.getCollisionShape(level, pos).isEmpty());
					out.addProperty("blockLight", level.getBrightness(LightLayer.BLOCK, pos));
					out.addProperty("skyLight", level.getBrightness(LightLayer.SKY, pos));
					out.addProperty("canSeeSky", level.canSeeSky(pos));
					JsonObject stateProps = blockProperties(state);
					if (!stateProps.isEmpty()) {
						out.add("properties", stateProps);
					}
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool scanNearbyBlocksTool() {
		return new Tool() {
			@Override
			public String name() {
				return "scan_nearby_blocks";
			}

			@Override
			public String description() {
				return "Scan non-air blocks around the player within a small radius (max 6). "
						+ "Optionally filter by block name substring (e.g. 'log', 'ore', 'water', 'chest').";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("radius", property("integer", "Search radius in blocks (1 to 6, default 3)."));
				props.add("filter", property("string", "Optional case-insensitive block id substring filter."));
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int radius = optionalInt(
						arguments,
						"radius",
						DEFAULT_SCAN_RADIUS,
						MIN_SCAN_RADIUS,
						MAX_SCAN_RADIUS
				);
				String filter = optionalString(arguments, "filter", "").toLowerCase(Locale.ROOT);

				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					Level level = client.level;
					if (p == null || level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					BlockPos origin = p.blockPosition();
					List<BlockMatch> matches = new ArrayList<>();
					for (int dx = -radius; dx <= radius; dx++) {
						if (context.isCancelled()) {
							return ToolResult.error("Scan cancelled.");
						}
						for (int dy = -radius; dy <= radius; dy++) {
							for (int dz = -radius; dz <= radius; dz++) {
								BlockPos pos = origin.offset(dx, dy, dz);
								BlockState state = level.getBlockState(pos);
								if (state.isAir()) {
									continue;
								}
								String id = blockId(state);
								if (!filter.isEmpty() && !id.toLowerCase(Locale.ROOT).contains(filter)) {
									continue;
								}
								int distSq = dx * dx + dy * dy + dz * dz;
								matches.add(new BlockMatch(pos, id, distSq));
							}
						}
					}

					matches.sort(Comparator.comparingInt(BlockMatch::distSq));
					JsonArray found = new JsonArray();
					int limit = Math.min(matches.size(), MAX_SCAN_RESULTS);
					for (int i = 0; i < limit; i++) {
						BlockMatch m = matches.get(i);
						JsonObject entry = new JsonObject();
						entry.addProperty("x", m.pos.getX());
						entry.addProperty("y", m.pos.getY());
						entry.addProperty("z", m.pos.getZ());
						entry.addProperty("block", m.id);
						found.add(entry);
					}

					JsonObject out = new JsonObject();
					out.addProperty("totalMatches", matches.size());
					out.addProperty("returned", limit);
					out.add("blocks", found);
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool scanNearbyEntitiesTool() {
		return new Tool() {
			@Override
			public String name() {
				return "scan_nearby_entities";
			}

			@Override
			public String description() {
				return "List nearby entities (mobs, players, dropped items, vehicles) sorted by distance.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("radius", property("integer", "Search radius in blocks (1 to 32, default 16)."));
				return objectSchema(props);
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				int radius = optionalInt(
						arguments,
						"radius",
						DEFAULT_ENTITY_RADIUS,
						MIN_ENTITY_RADIUS,
						MAX_ENTITY_RADIUS
				);
				double radiusSq = (double) radius * radius;

				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					if (p == null || client.level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}

					List<EntityMatch> matches = new ArrayList<>();
					for (Entity entity : client.level.entitiesForRendering()) {
						if (entity == p) {
							continue;
						}
						double distSq = p.distanceToSqr(entity);
						if (distSq <= radiusSq) {
							matches.add(new EntityMatch(entity, distSq));
						}
					}

					matches.sort(Comparator.comparingDouble(EntityMatch::distSq));
					JsonArray arr = new JsonArray();
					int limit = Math.min(matches.size(), MAX_ENTITY_RESULTS);
					for (int i = 0; i < limit; i++) {
						Entity e = matches.get(i).entity;
						double dist = Math.sqrt(matches.get(i).distSq);
						JsonObject entry = new JsonObject();
						entry.addProperty("type", entityTypeId(e));
						entry.addProperty("category", classifyEntity(e));
						entry.addProperty("name", e.getName().getString());
						entry.addProperty("distance", round2(dist));
						entry.addProperty("x", round2(e.getX()));
						entry.addProperty("y", round2(e.getY()));
						entry.addProperty("z", round2(e.getZ()));
						if (e instanceof LivingEntity living) {
							entry.addProperty("health", round2(living.getHealth()));
							entry.addProperty("maxHealth", round2(living.getMaxHealth()));
						}
						arr.add(entry);
					}

					JsonObject out = new JsonObject();
					out.addProperty("totalNearby", matches.size());
					out.addProperty("returned", limit);
					out.add("entities", arr);
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static Tool getInventoryTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_inventory";
			}

			@Override
			public String description() {
				return "Inspect the player's non-empty inventory slots (hotbar, main, armor, and offhand).";
			}

			@Override
			public JsonObject parametersSchema() {
				return objectSchema(new JsonObject());
			}

			@Override
			public PermissionKind permissionKind() {
				return PermissionKind.READ;
			}

			@Override
			public ToolResult execute(JsonObject arguments, ToolContext context) {
				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					if (p == null) {
						return ToolResult.error("Player is not currently in a world.");
					}
					Inventory inv = p.getInventory();
					int selected = inv.getSelectedSlot();

					JsonArray hotbar = new JsonArray();
					for (int slot = 0; slot < 9; slot++) {
						ItemStack stack = inv.getItem(slot);
						if (!stack.isEmpty()) {
							JsonObject item = describeItem(stack);
							item.addProperty("slot", slot);
							if (slot == selected) {
								item.addProperty("selected", true);
							}
							hotbar.add(item);
						}
					}

					JsonArray main = new JsonArray();
					for (int slot = 9; slot < 36; slot++) {
						ItemStack stack = inv.getItem(slot);
						if (!stack.isEmpty()) {
							JsonObject item = describeItem(stack);
							item.addProperty("slot", slot);
							main.add(item);
						}
					}

					JsonObject armor = new JsonObject();
					addIfPresent(armor, "head", p.getItemBySlot(EquipmentSlot.HEAD));
					addIfPresent(armor, "chest", p.getItemBySlot(EquipmentSlot.CHEST));
					addIfPresent(armor, "legs", p.getItemBySlot(EquipmentSlot.LEGS));
					addIfPresent(armor, "feet", p.getItemBySlot(EquipmentSlot.FEET));

					JsonObject out = new JsonObject();
					out.addProperty("selectedSlot", selected);
					out.add("hotbar", hotbar);
					out.add("main", main);
					if (!armor.isEmpty()) {
						out.add("armor", armor);
					}
					ItemStack offhand = p.getItemBySlot(EquipmentSlot.OFFHAND);
					if (!offhand.isEmpty()) {
						out.add("offhand", describeItem(offhand));
					}
					return ToolResult.ok(out.toString());
				});
			}
		};
	}

	private static EncodedScreenshot encodeScreenshot(NativeImage nativeImage, int maxWidth) throws IOException {
		int srcW = nativeImage.getWidth();
		int srcH = nativeImage.getHeight();
		BufferedImage full = new BufferedImage(srcW, srcH, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < srcH; y++) {
			for (int x = 0; x < srcW; x++) {
				// NativeImage.getPixel returns ARGB; drop alpha for JPEG encoding.
				full.setRGB(x, y, nativeImage.getPixel(x, y) & 0x00FFFFFF);
			}
		}

		BufferedImage target = full;
		if (srcW > maxWidth) {
			int dstW = maxWidth;
			int dstH = Math.max(1, (int) Math.round((double) srcH * dstW / srcW));
			target = new BufferedImage(dstW, dstH, BufferedImage.TYPE_INT_RGB);
			Graphics2D g = target.createGraphics();
			try {
				g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
				g.drawImage(full, 0, 0, dstW, dstH, null);
			} finally {
				g.dispose();
			}
		}

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
		try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
			writer.setOutput(ios);
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(JPEG_QUALITY);
			writer.write(null, new IIOImage(target, null, null), param);
		} finally {
			writer.dispose();
		}

		byte[] bytes = out.toByteArray();
		return new EncodedScreenshot(
				target.getWidth(),
				target.getHeight(),
				bytes.length,
				Base64.getEncoder().encodeToString(bytes)
		);
	}

	private static String exactStateSignature(BlockState state) {
		String id = blockId(state);
		StringBuilder sb = new StringBuilder(id);
		boolean[] first = {true};
		state.getValues().forEach(entry -> {
			sb.append(first[0] ? '[' : ',');
			first[0] = false;
			sb.append(entry.property().getName()).append('=').append(entry.valueName());
		});
		if (!first[0]) {
			sb.append(']');
		}
		return sb.toString();
	}

	private static String classifyEntity(Entity e) {
		if (e instanceof Player) {
			return "player";
		}
		if (e instanceof Enemy) {
			return "hostile";
		}
		if (e instanceof ItemEntity) {
			return "item";
		}
		if (e instanceof LivingEntity) {
			return "creature";
		}
		return "other";
	}

	private static JsonObject describeItem(ItemStack stack) {
		JsonObject obj = new JsonObject();
		if (stack.isEmpty()) {
			obj.addProperty("item", "empty");
			obj.addProperty("count", 0);
			return obj;
		}
		String id = shortId(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
		obj.addProperty("item", id);
		obj.addProperty("count", stack.getCount());
		if (stack.isDamaged()) {
			obj.addProperty("damage", stack.getDamageValue());
			obj.addProperty("maxDamage", stack.getMaxDamage());
		}
		return obj;
	}

	private static void addIfPresent(JsonObject parent, String key, ItemStack stack) {
		if (!stack.isEmpty()) {
			parent.add(key, describeItem(stack));
		}
	}

	private static JsonObject blockProperties(BlockState state) {
		JsonObject props = new JsonObject();
		state.getValues().forEach(entry ->
				props.addProperty(entry.property().getName(), entry.valueName()));
		return props;
	}

	private static String blockId(BlockState state) {
		return shortId(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
	}

	private static String entityTypeId(Entity entity) {
		return shortId(BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
	}

	private static boolean hasLoadedChunks(Level level, int minX, int minZ, int maxX, int maxZ) {
		for (int cx = minX >> 4; cx <= (maxX >> 4); cx++) {
			for (int cz = minZ >> 4; cz <= (maxZ >> 4); cz++) {
				if (!level.hasChunk(cx, cz)) {
					return false;
				}
			}
		}
		return true;
	}

	private static void requireLoadedChunks(Level level, int minX, int minZ, int maxX, int maxZ) {
		for (int cx = minX >> 4; cx <= (maxX >> 4); cx++) {
			for (int cz = minZ >> 4; cz <= (maxZ >> 4); cz++) {
				if (!level.hasChunk(cx, cz)) {
					throw new IllegalArgumentException(
							"Chunk (" + cx + ", " + cz + ") is not loaded; move closer or use a smaller box."
					);
				}
			}
		}
	}

	private static CapturedRegion captureRegion(
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			long volume,
			ToolContext context
	) {
		return GameThreadBridge.call(client -> {
			Level level = client.level;
			if (level == null) {
				return null;
			}
			requireLoadedChunks(level, minX, minZ, maxX, maxZ);
			if (context.isCancelled()) {
				throw new IllegalArgumentException("Render cancelled.");
			}
			if (level instanceof ClientLevel clientLevel) {
				return new CapturedRegion(
						null,
						RegionSnapshot.capture(clientLevel, minX, minY, minZ, maxX, maxY, maxZ)
				);
			}
			return new CapturedRegion(
					readRegionDataFromLevel(level, minX, minY, minZ, maxX, maxY, maxZ, volume, context),
					null
			);
		});
	}

	private static void logGpuFallback(Throwable t) {
		if (WARNED_GPU_FALLBACKS.add(t.getClass().getName())) {
			LOG.log(
					java.util.logging.Level.WARNING,
					"RenderPearl offscreen renderer unavailable; falling back to software RegionRenderer: " + t.getMessage(),
					t
			);
		}
	}

	private static RegionRenderer.RegionData readRegionDataFromLevel(
			Level level,
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			long volume,
			ToolContext context
	) {
		requireLoadedChunks(level, minX, minZ, maxX, maxZ);

		Map<String, Integer> paletteMap = new LinkedHashMap<>();
		List<String> palette = new ArrayList<>();
		int[] voxels = new int[(int) volume];
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		int idx = 0;
		for (int y = minY; y <= maxY; y++) {
			if (context.isCancelled()) {
				throw new IllegalArgumentException("Render cancelled.");
			}
			for (int z = minZ; z <= maxZ; z++) {
				for (int x = minX; x <= maxX; x++) {
					cursor.set(x, y, z);
					String sig = exactStateSignature(level.getBlockState(cursor));
					Integer pIdx = paletteMap.get(sig);
					if (pIdx == null) {
						pIdx = palette.size();
						paletteMap.put(sig, pIdx);
						palette.add(sig);
					}
					voxels[idx++] = pIdx;
				}
			}
		}
		return new RegionRenderer.RegionData(
				minX, minY, minZ, maxX, maxY, maxZ, palette.toArray(String[]::new), voxels
		);
	}

	private static JsonObject highlightArraySchema() {
		JsonObject boxProps = new JsonObject();
		boxProps.add("x1", property("integer", "Min X"));
		boxProps.add("y1", property("integer", "Min Y"));
		boxProps.add("z1", property("integer", "Min Z"));
		boxProps.add("x2", property("integer", "Max X"));
		boxProps.add("y2", property("integer", "Max Y"));
		boxProps.add("z2", property("integer", "Max Z"));
		JsonObject hlArr = new JsonObject();
		hlArr.addProperty("type", "array");
		hlArr.add("items", objectSchema(boxProps, "x1", "y1", "z1", "x2", "y2", "z2"));
		return hlArr;
	}

	private static List<String> parseHideGlobs(JsonObject arguments) {
		List<String> hideGlobs = new ArrayList<>();
		if (arguments != null && arguments.has("hide") && arguments.get("hide").isJsonArray()) {
			for (JsonElement e : arguments.getAsJsonArray("hide")) {
				if (e.isJsonPrimitive()) {
					hideGlobs.add(e.getAsString());
				}
			}
		}
		return hideGlobs;
	}

	private static List<RegionRenderer.HighlightBox> parseHighlights(JsonObject arguments) {
		List<RegionRenderer.HighlightBox> highlights = new ArrayList<>();
		if (arguments != null && arguments.has("highlight") && arguments.get("highlight").isJsonArray()) {
			for (JsonElement e : arguments.getAsJsonArray("highlight")) {
				if (e.isJsonObject()) {
					JsonObject b = e.getAsJsonObject();
					highlights.add(new RegionRenderer.HighlightBox(
							Math.min(requireInt(b, "x1"), requireInt(b, "x2")),
							Math.min(requireInt(b, "y1"), requireInt(b, "y2")),
							Math.min(requireInt(b, "z1"), requireInt(b, "z2")),
							Math.max(requireInt(b, "x1"), requireInt(b, "x2")),
							Math.max(requireInt(b, "y1"), requireInt(b, "y2")),
							Math.max(requireInt(b, "z1"), requireInt(b, "z2"))
					));
				}
			}
		}
		return highlights;
	}

	private static Integer optionalNullableInt(JsonObject arguments, String field) {
		return (arguments != null && arguments.has(field) && !arguments.get(field).isJsonNull())
				? requireInt(arguments, field)
				: null;
	}

	private static double optionalDouble(
			JsonObject arguments,
			String field,
			double defaultValue,
			double min,
			double max
	) {
		if (arguments == null || !arguments.has(field) || arguments.get(field).isJsonNull()) {
			return defaultValue;
		}
		double value = requireFiniteDouble(arguments, field);
		return Math.max(min, Math.min(max, value));
	}

	private record CapturedRegion(RegionRenderer.RegionData data, RegionSnapshot snapshot) {
		RegionRenderer.RegionData requireData() {
			return data != null ? data : snapshot.toRegionData();
		}
	}

	private record EncodedScreenshot(int width, int height, int rawByteCount, String base64) {}

	private record BlockMatch(BlockPos pos, String id, int distSq) {}

	private record EntityMatch(Entity entity, double distSq) {}
}
