package dev.anvil.mod.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;
import dev.anvil.core.tool.ToolContext;
import dev.anvil.core.tool.ToolRegistry;
import dev.anvil.core.tool.ToolResult;
import dev.anvil.mod.bridge.GameThreadBridge;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static dev.anvil.mod.tools.ToolSupport.objectSchema;
import static dev.anvil.mod.tools.ToolSupport.optionalInt;
import static dev.anvil.mod.tools.ToolSupport.optionalString;
import static dev.anvil.mod.tools.ToolSupport.property;
import static dev.anvil.mod.tools.ToolSupport.requireInt;
import static dev.anvil.mod.tools.ToolSupport.round2;
import static dev.anvil.mod.tools.ToolSupport.shortId;

/**
 * Read-only perception tools giving the LLM compact, high-signal awareness of the Minecraft world:
 * player state, spatial ASCII surroundings map, crosshair target, point block inspection,
 * filtered block scans, nearby entities, and full inventory.
 */
final class PerceptionTools {

	private static final int MIN_SCAN_RADIUS = 1;
	private static final int MAX_SCAN_RADIUS = 6;
	private static final int DEFAULT_SCAN_RADIUS = 3;
	private static final int MAX_SCAN_RESULTS = 120;

	private static final int MIN_MAP_RADIUS = 3;
	private static final int MAX_MAP_RADIUS = 10;
	private static final int DEFAULT_MAP_RADIUS = 6;

	private static final int MIN_ENTITY_RADIUS = 1;
	private static final int MAX_ENTITY_RADIUS = 32;
	private static final int DEFAULT_ENTITY_RADIUS = 16;
	private static final int MAX_ENTITY_RESULTS = 25;

	private PerceptionTools() {}

	static void registerAll(ToolRegistry registry) {
		registry
				.register(getPlayerStateTool())
				.register(getSurroundingsSummaryTool())
				.register(getTargetInfoTool())
				.register(getBlockAtTool())
				.register(scanNearbyBlocksTool())
				.register(scanNearbyEntitiesTool())
				.register(getInventoryTool());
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

	private static Tool getSurroundingsSummaryTool() {
		return new Tool() {
			@Override
			public String name() {
				return "get_surroundings_summary";
			}

			@Override
			public String description() {
				return "Get a compact top-down ASCII map around the player (eye-level + ground context) "
						+ "plus counts and nearest coordinates of notable blocks (trees, ores, water, lava, "
						+ "containers, workstations, beds). Use this first to orient yourself.";
			}

			@Override
			public JsonObject parametersSchema() {
				JsonObject props = new JsonObject();
				props.add("radius", property("integer", "Horizontal map radius in blocks (3 to 10, default 6)."));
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
						DEFAULT_MAP_RADIUS,
						MIN_MAP_RADIUS,
						MAX_MAP_RADIUS
				);

				return GameThreadBridge.call(client -> {
					LocalPlayer p = client.player;
					Level level = client.level;
					if (p == null || level == null) {
						return ToolResult.error("Player is not currently in a world.");
					}

					BlockPos origin = p.blockPosition();
					Direction facing = p.getDirection();
					StringBuilder sb = new StringBuilder();
					sb.append("Player at (").append(origin.getX()).append(", ").append(origin.getY())
							.append(", ").append(origin.getZ()).append(") facing ").append(facing.getName())
							.append(" | radius=").append(radius).append('\n');
					sb.append("Top-down map (North=-Z up, West=-X left, @=player, feet level y=")
							.append(origin.getY()).append("):\n");

					for (int dz = -radius; dz <= radius; dz++) {
						if (context.isCancelled()) {
							return ToolResult.error("Surroundings summary cancelled.");
						}
						for (int dx = -radius; dx <= radius; dx++) {
							if (dx == 0 && dz == 0) {
								sb.append('@');
								continue;
							}
							BlockPos feet = origin.offset(dx, 0, dz);
							BlockPos head = feet.above();
							BlockPos below = feet.below();
							sb.append(classifyColumnCell(level, feet, head, below));
						}
						sb.append('\n');
					}

					sb.append("Legend: @=player .=walkable ^=step_up v=drop #=wall ~=water L=lava ")
							.append("T=wood/leaves O=ore C=station/container\n");

					Map<String, NotableStats> notable = scanNotableBlocks(level, origin, radius, 4, context);
					if (notable == null) {
						return ToolResult.error("Surroundings summary cancelled.");
					}
					if (!notable.isEmpty()) {
						sb.append("Notable nearby blocks:\n");
						notable.entrySet().stream()
								.sorted(Comparator.comparingInt(e -> e.getValue().nearestDistSq))
								.limit(12)
								.forEach(entry -> {
									NotableStats st = entry.getValue();
									sb.append("- ").append(entry.getKey())
											.append(" x").append(st.count)
											.append(" (nearest at ").append(st.nearest.getX())
											.append(", ").append(st.nearest.getY())
											.append(", ").append(st.nearest.getZ())
											.append(", dist ").append(round2(Math.sqrt(st.nearestDistSq)))
											.append(")\n");
								});
					}
					return ToolResult.ok(sb.toString().trim());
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
					out.addProperty("solid", isSolidForMovement(level, pos, state));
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

	private static char classifyColumnCell(Level level, BlockPos feet, BlockPos head, BlockPos below) {
		BlockState feetState = level.getBlockState(feet);
		BlockState headState = level.getBlockState(head);
		BlockState belowState = level.getBlockState(below);

		char special = specialSymbol(feetState);
		if (special != 0) {
			return special;
		}
		special = specialSymbol(headState);
		if (special != 0) {
			return special;
		}
		boolean feetSolid = isSolidForMovement(level, feet, feetState);
		boolean headSolid = isSolidForMovement(level, head, headState);
		boolean belowSolid = isSolidForMovement(level, below, belowState);
		if (feetSolid && headSolid) {
			return '#';
		}
		if (feetSolid && !headSolid) {
			return '^';
		}
		if (!belowSolid) {
			char belowSpecial = specialSymbol(belowState);
			return belowSpecial != 0 ? belowSpecial : 'v';
		}
		return '.';
	}

	private static boolean isSolidForMovement(Level level, BlockPos pos, BlockState state) {
		return !state.getCollisionShape(level, pos).isEmpty();
	}

	private static char specialSymbol(BlockState state) {
		if (state.isAir()) {
			return 0;
		}
		String id = blockId(state);
		if (id.contains("water")) {
			return '~';
		}
		if (id.contains("lava")) {
			return 'L';
		}
		if (id.endsWith("_log") || id.endsWith("_leaves")) {
			return 'T';
		}
		if (id.contains("_ore")) {
			return 'O';
		}
		if (isContainerOrStation(id)) {
			return 'C';
		}
		return 0;
	}

	private static Map<String, NotableStats> scanNotableBlocks(
			Level level,
			BlockPos origin,
			int horizRadius,
			int vertRadius,
			ToolContext context
	) {
		Map<String, NotableStats> notable = new LinkedHashMap<>();
		for (int dx = -horizRadius; dx <= horizRadius; dx++) {
			if (context.isCancelled()) {
				return null;
			}
			for (int dy = -vertRadius; dy <= vertRadius; dy++) {
				for (int dz = -horizRadius; dz <= horizRadius; dz++) {
					BlockPos pos = origin.offset(dx, dy, dz);
					BlockState state = level.getBlockState(pos);
					if (state.isAir()) {
						continue;
					}
					String id = blockId(state);
					if (!isNotableBlock(id)) {
						continue;
					}
					int distSq = dx * dx + dy * dy + dz * dz;
					NotableStats stats = notable.computeIfAbsent(id, k -> new NotableStats(pos, distSq));
					stats.count++;
					if (distSq < stats.nearestDistSq) {
						stats.nearest = pos;
						stats.nearestDistSq = distSq;
					}
				}
			}
		}
		return notable;
	}

	private static boolean isNotableBlock(String id) {
		return id.contains("_ore")
				|| id.endsWith("_log")
				|| id.equals("water")
				|| id.equals("lava")
				|| isContainerOrStation(id);
	}

	private static boolean isContainerOrStation(String id) {
		return id.contains("chest")
				|| id.contains("furnace")
				|| id.contains("crafting_table")
				|| id.contains("anvil")
				|| id.contains("bed")
				|| id.contains("barrel")
				|| id.contains("smoker")
				|| id.contains("enchanting_table")
				|| id.contains("spawner");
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

	private record BlockMatch(BlockPos pos, String id, int distSq) {}

	private record EntityMatch(Entity entity, double distSq) {}

	private static final class NotableStats {
		int count;
		BlockPos nearest;
		int nearestDistSq;

		NotableStats(BlockPos nearest, int nearestDistSq) {
			this.nearest = nearest;
			this.nearestDistSq = nearestDistSq;
		}
	}
}
