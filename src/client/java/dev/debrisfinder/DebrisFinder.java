package dev.debrisfinder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.HashSet;
import java.util.Set;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import org.lwjgl.sdl.SDLScancode;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.gizmos.TextGizmo;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.ARGB;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.Level;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;

public class DebrisFinder implements ClientModInitializer {
	private static final int RADIUS = 6;          // chunks in each direction
	private static final int SCAN_INTERVAL = 20;  // ticks (1 second)

	private List<BlockPos> found = List.of();
	private List<BlockPos> lava = List.of();
	private List<BlockPos> route = List.of();
	private BlockPos danger;
	private String banner = "";
	private int bannerColor;
	private long bannerUntil;
	private boolean noRoute;
	private boolean lowHealth;
	private String stop = "";
	private List<BlockPos> plug = List.of();
	private int spareBlocks;
	private String mobText = "";
	private List<BlockPos> candidates = List.of(); // nearest 8, for routing
	private BlockPos routeTarget;
	private String blocked = "";
	private BlockPos goal; // set by /debris goto or home
	private static final Path HOME = FabricLoader.getInstance().getConfigDir().resolve("debrisfinder-home.txt");
	private boolean enabled = true;
	private int ticks;

	@Override
	public void onInitializeClient() {
		KeyMapping toggle = KeyMappingHelper.registerKeyMapping(new KeyMapping(
				"key.debrisfinder.toggle", InputConstants.Type.KEYBOARD,
				SDLScancode.SDL_SCANCODE_N, KeyMapping.Category.MISC));

		registerCommands();

		// Large text near the top of the screen, so warnings aren't missed in chat.
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("debrisfinder", "banner"), (graphics, delta) -> {
			var font = Minecraft.getInstance().font;
			var player = Minecraft.getInstance().player;
			if (enabled && player != null && player.level().dimension() == Level.NETHER && !player.isShiftKeyDown()) {
				BlockPos aim = goal != null ? goal : found.isEmpty() ? null : found.get(0);
				String status = aim == null ? "Debris: none in loaded chunks"
						: (goal != null ? "Target: " : "Debris: ") + describe(player.blockPosition(), aim)
						+ (route.isEmpty() ? " | no safe route" : " | break the striped blocks");
				if (goal == null && !blocked.isEmpty() && aim != null) {
					status = routeTarget != null && !route.isEmpty()
							? "Guiding to debris " + describe(player.blockPosition(), routeTarget) + " (" + blocked + ")"
							: "No safe route: " + blocked;
				}
				graphics.centeredText(font, status, graphics.guiWidth() / 2, 30, 0xFF55FFFF);
			}
			if (enabled && !stop.isEmpty()) {
				graphics.fill(0, 44, graphics.guiWidth(), 60, 0xC0AA0000);
				graphics.centeredText(font, "STOP! " + stop, graphics.guiWidth() / 2, 48, 0xFFFFFFFF);
			}
			if (enabled && player != null && player.level().dimension() == Level.NETHER && spareBlocks < 16) {
				graphics.centeredText(font, "Carry more blocks: " + spareBlocks + "/16", graphics.guiWidth() / 2, 64, 0xFFFFAA00);
			}
			if (enabled && player != null && player.level().dimension() == Level.NETHER && !mobText.isEmpty()) {
				graphics.centeredText(font, mobText, graphics.guiWidth() / 2, 76, 0xFFFFAA00);
			}
			if (enabled && player != null && player.level().dimension() == Level.NETHER) {
				List<String> lines = new ArrayList<>();
				List<Integer> colors = new ArrayList<>();
				String[] key = {"Pink: ancient debris", "White: debris you are heading to", "Blue stripes: break",
						"Green: place a block", "Orange-red: lava", "Red: danger, don't mine"};
				int[] keyColors = {0xFFFF3CDC, 0xFFFFFFFF, 0xFF50DCFF, 0xFF28FF5A, 0xFFFF6428, 0xFFFF3333};
				for (int i = 0; i < key.length; i++) {
					lines.add(key[i]);
					colors.add(keyColors[i]);
				}
				for (String info : new String[] {
						"Numbers: break or place order",
						route.isEmpty() ? "Route: none" : "Route: ready",
						"Spare blocks: " + spareBlocks,
						"Health: " + Math.round(player.getHealth() / 2) + " hearts",
						"N: on/off  Sneak: hide breaking"}) {
					lines.add(info);
					colors.add(0xFFDDDDDD);
				}
				int width = 0;
				for (String line : lines) width = Math.max(width, font.width(line));
				int left = graphics.guiWidth() - width - 8;
				int top = graphics.guiHeight() / 2 - lines.size() * 5;
				graphics.fill(left - 4, top - 4, graphics.guiWidth() - 2, top + lines.size() * 10 + 2, 0x90000000);
				for (int i = 0; i < lines.size(); i++) {
					graphics.text(font, lines.get(i), left, top + i * 10, colors.get(i));
				}
			}
			if (System.currentTimeMillis() > bannerUntil) return;
			int x = graphics.guiWidth() / 2;
			int y = graphics.guiHeight() / 5;
			int half = font.width(banner) / 2 + 6;
			graphics.fill(x - half, y - 5, x + half, y + 13, 0xB0000000);
			graphics.centeredText(font, banner, x, y, bannerColor);
		});

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (toggle.consumeClick()) {
				enabled = !enabled;
				ticks = 0;
				if (client.player != null) {
					announce("Debris Finder: " + (enabled ? "ON" : "OFF"), 0xFFFFFFFF);
				}
			}

			// Nether only, and hidden while sneaking.
			if (!enabled || client.level == null || client.player == null
					|| client.level.dimension() != Level.NETHER) {
				stop = "";
				plug = List.of();
				found = List.of();
				lava = List.of();
				route = List.of();
				danger = null;
				return;
			}

			if (ticks % SCAN_INTERVAL == 0) {
				BlockPos feet = client.player.blockPosition();
				List<BlockPos> all = new ArrayList<>(scan(client));
				all.sort(Comparator.comparingDouble((BlockPos p) -> p.distSqr(feet)));
				found = List.copyOf(all.subList(0, Math.min(3, all.size())));
				candidates = List.copyOf(all.subList(0, Math.min(8, all.size())));
			}
			// Every half second: re-check the route, and plan a new one if it is no longer good.
			if (goal != null && client.player.blockPosition().distManhattan(goal) <= 2) {
				goal = null;
				route = List.of();
				announce("You have arrived", 0xFF55FF55);
			}
			if (ticks % 10 == 0) {
				route = stillSafe(client.level, client.player.blockPosition(), route);
				if (route.isEmpty() || ticks % 40 == 0) {
					route = List.of();
					if (goal != null) {
						route = findRoute(client.level, client.player.blockPosition(), goal, true);
					} else {
						// Nearest safe debris first. At most 3 searches, to avoid lag.
						routeTarget = null;
						blocked = "";
						int searches = 0;
						for (BlockPos target : candidates) {
							boolean lavaBeside = lavaCanFlowTo(client.level, target);
							if (!lavaBeside) {
								route = findRoute(client.level, client.player.blockPosition(), target, false);
								searches++;
							}
							if (!route.isEmpty()) {
								routeTarget = target;
								break;
							}
							if (blocked.isEmpty()) blocked = lavaBeside ? "nearest is by lava" : "no safe path to nearest";
							if (searches >= 3) break;
						}
					}
				}
			}
			boolean missing = enabled && ticks > 0 && route.isEmpty() && (goal != null || !found.isEmpty());
			if (missing && !noRoute && ticks % 10 == 0) announce("No safe route found here", 0xFFFFAA00);
			if (ticks % 10 == 0) noRoute = missing;

			boolean hurt = client.player.getHealth() <= 8;
			if (hurt && !lowHealth) {
				announce("WARNING: LOW HEALTH", 0xFFFF5555);
				client.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.5f);
			}
			lowHealth = hurt;
			warn(client);
			checkAround(client);
			if (ticks % 10 == 0) checkMobs(client);
			if (ticks % 5 == 0) {
				scanHazards(client);
			}
			ticks++;
		});

		LevelRenderEvents.BEFORE_GIZMOS.register(context -> {
			Minecraft client = Minecraft.getInstance();
			for (int i = 0; i < found.size() && client.player != null; i++) {
				BlockPos pos = found.get(i);
				draw(pos, ARGB.color(255, 255, 60, 220));
				Gizmos.billboardText((i + 1) + ": " + describe(client.player.blockPosition(), pos),
						Vec3.atCenterOf(pos).add(0, 0.9, 0), TextGizmo.Style.whiteAndCentered()).setAlwaysOnTop();
			}
			boolean sneaking = client.player != null && client.player.isShiftKeyDown();
			if (client.level != null) drawMiningGuide(client.level, sneaking);
			// Green: put a block here to shut out lava next to you.
			for (BlockPos pos : plug) {
				draw(pos, ARGB.color(255, 40, 255, 90));
			}
			// White box on the debris the stripes lead to.
			if (goal == null && routeTarget != null && !route.isEmpty()) draw(routeTarget, ARGB.color(255, 255, 255, 255));
			if (danger != null) {
				draw(danger, ARGB.color(255, 255, 0, 0));
			}
			for (BlockPos pos : lava) {
				draw(pos, ARGB.color(255, 255, 40, 0));
			}
		});
	}

	// Client commands: handled on this computer, never sent to the server.
	private void registerCommands() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
				ClientCommands.literal("debris")
						.then(ClientCommands.literal("sethome").executes(context -> {
							BlockPos pos = context.getSource().getPlayer().blockPosition();
							if (context.getSource().getPlayer().level().dimension() != Level.NETHER) {
								context.getSource().sendFeedback(Component.literal("Set home while in the Nether"));
								announce("Set home while in the Nether", 0xFFFFFF55);
								return 0;
							}
							try {
								Files.writeString(HOME, pos.getX() + " " + pos.getY() + " " + pos.getZ());
								context.getSource().sendFeedback(Component.literal("Home set"));
								announce("Home set", 0xFFFFFF55);
							} catch (IOException e) {
								context.getSource().sendFeedback(Component.literal("Could not save home"));
								announce("Could not save home", 0xFFFFFF55);
							}
							return 1;
						}))
						.then(ClientCommands.literal("home").executes(context -> {
							try {
								String[] p = Files.readString(HOME).trim().split(" ");
								navigate(new BlockPos(Integer.parseInt(p[0]), Integer.parseInt(p[1]), Integer.parseInt(p[2])));
								context.getSource().sendFeedback(Component.literal("Guiding you home"));
								announce("Guiding you home", 0xFFFFFF55);
							} catch (IOException | RuntimeException e) {
								context.getSource().sendFeedback(Component.literal("No home set. Use /debris sethome"));
								announce("No home set. Use /debris sethome", 0xFFFFFF55);
							}
							return 1;
						}))
						.then(ClientCommands.literal("goto")
								.then(ClientCommands.argument("x", IntegerArgumentType.integer())
										.then(ClientCommands.argument("y", IntegerArgumentType.integer())
												.then(ClientCommands.argument("z", IntegerArgumentType.integer()).executes(context -> {
													navigate(new BlockPos(IntegerArgumentType.getInteger(context, "x"),
															IntegerArgumentType.getInteger(context, "y"),
															IntegerArgumentType.getInteger(context, "z")));
													context.getSource().sendFeedback(Component.literal("Guiding you there (Nether only)"));
								announce("Guiding you there (Nether only)", 0xFFFFFF55);
													return 1;
												})))))
						.then(ClientCommands.literal("stop").executes(context -> {
							goal = null;
							route = List.of();
							context.getSource().sendFeedback(Component.literal("Back to finding debris"));
								announce("Back to finding debris", 0xFFFFFF55);
							return 1;
						}))));
	}

	// Lava or a big drop right beside the player, and how many spare blocks are carried.
	private void checkAround(Minecraft client) {
		ClientLevel level = client.level;
		BlockPos feet = client.player.blockPosition();
		List<BlockPos> lavaSides = new ArrayList<>();
		boolean drop = false;

		for (Direction dir : Direction.Plane.HORIZONTAL) {
			BlockPos side = feet.relative(dir);
			for (BlockPos pos : List.of(side, side.above())) {
				if (level.getBlockState(pos).getFluidState().is(FluidTags.LAVA)) lavaSides.add(pos);
			}
			if (level.getBlockState(side).getCollisionShape(level, side).isEmpty()
					&& !level.getBlockState(side).getFluidState().is(FluidTags.LAVA) && openBelow(level, side)) {
				drop = true;
			}
		}
		if (level.getBlockState(feet.above(2)).getFluidState().is(FluidTags.LAVA)) lavaSides.add(feet.above(2));

		String previous = stop;
		plug = lavaSides;
		stop = !lavaSides.isEmpty() ? "Lava next to you" : drop ? "Big drop next to you" : "";
		if (!stop.isEmpty() && !stop.equals(previous)) {
			client.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.5f);
		}

		int count = 0;
		for (int i = 0; i < client.player.getInventory().getContainerSize(); i++) {
			ItemStack stack = client.player.getInventory().getItem(i);
			if (stack.is(Items.NETHERRACK) || stack.is(Items.COBBLESTONE) || stack.is(Items.COBBLED_DEEPSLATE)
					|| stack.is(Items.BLACKSTONE) || stack.is(Items.BASALT)) {
				count += stack.getCount();
			}
		}
		spareBlocks = count;
	}

	// Warns about hostile mobs. Piglins that may be neutral are left out.
	private void checkMobs(Minecraft client) {
		Mob nearest = null;
		for (Mob mob : client.level.getEntitiesOfClass(Mob.class, client.player.getBoundingBox().inflate(24),
				m -> m instanceof Enemy && !m.getClass().getSimpleName().equals("ZombifiedPiglin")
						&& !m.getClass().getSimpleName().equals("EnderMan"))) {
			if (nearest == null || mob.distanceTo(client.player) < nearest.distanceTo(client.player)) nearest = mob;
		}
		String text = nearest == null ? ""
				: "Mob: " + nearest.getName().getString() + " " + Math.round(nearest.distanceTo(client.player)) + "m";
		if (!text.isEmpty() && mobText.isEmpty()) {
			announce("MOB NEARBY: " + nearest.getName().getString(), 0xFFFFAA00);
			client.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 1.0f);
		}
		mobText = text;
	}

	private void announce(String text, int color) {
		banner = text;
		bannerColor = color;
		bannerUntil = System.currentTimeMillis() + 3000;
	}

	private void navigate(BlockPos destination) {
		goal = destination;
		route = List.of();
		enabled = true;
		ticks = 0;
	}

	private static void draw(BlockPos pos, int color) {
		Gizmos.cuboid(pos, GizmoStyle.stroke(color, 3.0f)).setAlwaysOnTop();
	}

	private static String describe(BlockPos from, BlockPos to) {
		int dx = to.getX() - from.getX();
		int dy = to.getY() - from.getY();
		int dz = to.getZ() - from.getZ();
		String ns = Math.abs(dz) * 2 < Math.abs(dx) ? "" : dz < 0 ? "N" : "S";
		String ew = Math.abs(dx) * 2 < Math.abs(dz) ? "" : dx < 0 ? "W" : "E";
		String height = dy == 0 ? "level" : Math.abs(dy) + (dy > 0 ? " up" : " down");
		return Math.round(Math.sqrt(from.distSqr(to))) + "m " + ns + ew + ", " + height;
	}

	// Red outline and a sound when the block you look at hides a danger.
	private void warn(Minecraft client) {
		BlockPos previous = danger;
		danger = null;
		String reason = null;

		if (client.hitResult instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
			ClientLevel level = client.level;
			BlockPos target = hit.getBlockPos();
			BlockPos behind = target.relative(hit.getDirection().getOpposite());

			if (lavaCanFlowTo(level, target)) {
				reason = "LAVA can flow through";
			}
			if (openBelow(level, target) && (target.equals(client.player.blockPosition().below()) || isTarget(level.getBlockState(target)))) {
				reason = "DO NOT stand on this, lava or a drop is below";
			}
			for (Direction dir : Direction.Plane.HORIZONTAL) {
				if (reason != null || dir == hit.getDirection() || target.getY() < client.player.getBlockY()) continue;
				BlockPos next = target.relative(dir);
				if (level.getBlockState(next).getCollisionShape(level, next).isEmpty() && openBelow(level, next.above())) {
					reason = "Cave or drop behind this block";
				}
			}
			if (reason != null) danger = target.immutable();
		}

		if (danger != null && !danger.equals(previous)) {
			announce("DANGER: " + reason, 0xFFFF5555);
			client.player.playSound(SoundEvents.NOTE_BLOCK_PLING.value(), 1.0f, 0.5f);
		}
	}

	private static boolean safeStep(ClientLevel level, BlockPos feet, Map<BlockPos, Boolean> cache) {
		BlockState floor = level.getBlockState(feet.below());
		// A missing floor (air or lava) is allowed: the guide asks for a block there.
		if (floor.getFluidState().is(FluidTags.WATER)) return false;
		if (floor.is(Blocks.MAGMA_BLOCK)) return false;
		for (int y = 0; y < 2; y++) {
			BlockPos pos = feet.above(y);
			if (level.getBlockState(pos).getDestroySpeed(level, pos) < 0) return false;
			BlockState state = level.getBlockState(pos);
			if (state.getFluidState().is(FluidTags.LAVA)) return false;
			if (state.getCollisionShape(level, pos).isEmpty() && lavaCanFlowTo(level, pos)) return false;
			if (level.getBlockState(pos).is(Blocks.FIRE) || level.getBlockState(pos).is(Blocks.SOUL_FIRE)) return false;
		}
		// Two blocks up also covers the extra headroom used on stairs.
		return !(level.getBlockState(feet.above(2)).getBlock() instanceof FallingBlock)
				&& !(level.getBlockState(feet.above(3)).getBlock() instanceof FallingBlock);
	}

	// Follows the open space touching a block, sideways and upward, looking for lava that could pour in.
	private static boolean lavaCanFlowTo(ClientLevel level, BlockPos block) {
		ArrayDeque<BlockPos> queue = new ArrayDeque<>();
		Set<BlockPos> seen = new HashSet<>();
		queue.add(block);
		seen.add(block);

		while (!queue.isEmpty() && seen.size() < 200) {
			BlockPos pos = queue.poll();
			for (Direction dir : Direction.values()) {
				if (dir == Direction.DOWN) continue;
				BlockPos next = pos.relative(dir);
				if (Math.abs(next.getX() - block.getX()) > 7 || Math.abs(next.getZ() - block.getZ()) > 7
						|| next.getY() - block.getY() > 8 || !seen.add(next)) continue;
				BlockState state = level.getBlockState(next);
				if (state.getFluidState().is(FluidTags.LAVA)) return true;
				if (state.getCollisionShape(level, next).isEmpty() || state.getBlock() instanceof FallingBlock) {
					queue.add(next);
				}
			}
		}
		return false;
	}

	// Drops the steps already walked. Empty if the player left the route or it became unsafe.
	private static List<BlockPos> stillSafe(ClientLevel level, BlockPos feet, List<BlockPos> path) {
		if (path.size() < 2) return List.of();
		// A full debris route ends inside the debris; a partial one ends in an ordinary step.
		int end = isTarget(level.getBlockState(path.get(path.size() - 1))) ? path.size() - 1 : path.size();
		int nearest = 0;
		for (int i = 1; i < end; i++) {
			if (path.get(i).distSqr(feet) < path.get(nearest).distSqr(feet)) nearest = i;
		}
		if (path.get(nearest).distManhattan(feet) > 2) return List.of();

		Map<BlockPos, Boolean> cache = new HashMap<>();
		for (int i = nearest + 1; i < Math.min(nearest + 11, end); i++) {
			BlockPos pos = path.get(i);
			if (!safeStep(level, pos, cache)) return List.of();
			for (BlockPos block : blocksToMine(level, path.get(i - 1), pos)) {
				if (lavaCanFlowTo(level, block)) return List.of();
			}
		}
		return List.copyOf(path.subList(nearest, path.size()));
	}

	// Solid blocks to remove to move one step, including stair headroom.
	private static List<BlockPos> blocksToMine(ClientLevel level, BlockPos from, BlockPos to) {
		List<BlockPos> blocks = new ArrayList<>();
		blocks.add(to.above());
		blocks.add(to);
		if (to.getY() > from.getY()) blocks.add(from.above(2));
		if (to.getY() < from.getY()) blocks.add(to.above(2));
		blocks.removeIf(p -> level.getBlockState(p).getCollisionShape(level, p).isEmpty());
		return blocks;
	}

	// Border plus top-left to bottom-right stripes on the next blocks to mine.
	// While sneaking only the "place block" markers are drawn, since that is when blocks get placed.
	private void drawMiningGuide(ClientLevel level, boolean sneaking) {
		int color = ARGB.color(255, 80, 220, 255);
		int order = 1;
		for (int i = 1; i < Math.min(11, route.size()); i++) {
			if (isTarget(level.getBlockState(route.get(i)))) break;
			BlockPos from = route.get(i - 1);
			BlockPos to = route.get(i);
			Direction forward = to.getX() > from.getX() ? Direction.EAST : to.getX() < from.getX() ? Direction.WEST
					: to.getZ() > from.getZ() ? Direction.SOUTH : Direction.NORTH;
			Direction right = forward.getClockWise();

			for (BlockPos block : sneaking ? List.<BlockPos>of() : blocksToMine(level, from, to)) {
				if (order <= 6) {
					Gizmos.billboardText(String.valueOf(order++), Vec3.atCenterOf(block).add(
							-0.55 * forward.getStepX(), 0, -0.55 * forward.getStepZ()), TextGizmo.Style.whiteAndCentered());
				}
				Gizmos.cuboid(new AABB(block).inflate(0.003), GizmoStyle.stroke(color, 3.0f));
				// Middle of the face the player is looking at.
				Vec3 face = Vec3.atCenterOf(block).add(-0.502 * forward.getStepX(), 0, -0.502 * forward.getStepZ());
				double[][] stripes = {{0, 0.5, 0.5, 0}, {0, 1, 1, 0}, {0.5, 1, 1, 0.5}};
				for (double[] l : stripes) {
					Gizmos.line(
							face.add(right.getStepX() * (l[0] - 0.5), l[1] - 0.5, right.getStepZ() * (l[0] - 0.5)),
							face.add(right.getStepX() * (l[2] - 0.5), l[3] - 0.5, right.getStepZ() * (l[2] - 0.5)),
							color, 3.0f);
				}
			}

			// Break first, then place this block, then step forward.
			if (needsBlock(level, to)) {
				BlockPos gap = to.below();
				Gizmos.cuboid(new AABB(gap).inflate(0.003), GizmoStyle.stroke(ARGB.color(255, 40, 255, 90), 4.0f));
				if (order <= 6) {
					Gizmos.billboardText(order++ + ": place block", Vec3.atCenterOf(gap).add(0, 0.6, 0),
							TextGizmo.Style.whiteAndCentered());
				}
			}
		}
	}

	private record Node(BlockPos pos, int cost, int score) {}

	// A* over a 1x2 tunnel with one-block stairs. Empty if no safe route is found.
	private static List<BlockPos> findRoute(ClientLevel level, BlockPos start, BlockPos target, boolean travelling) {
		PriorityQueue<Node> open = new PriorityQueue<>(Comparator.comparingInt(Node::score));
		Map<BlockPos, BlockPos> parent = new HashMap<>();
		Map<BlockPos, Integer> best = new HashMap<>();
		Map<BlockPos, Boolean> cache = new HashMap<>();
		Map<BlockPos, Boolean> flow = new HashMap<>();
		// Never lead to debris that would open into lava.
		if (!travelling && lavaCanFlowTo(level, target)) return List.of();
		BlockPos closest = start;
		open.add(new Node(start, 0, start.distManhattan(target)));
		best.put(start, 0);

		for (int visited = 0; !open.isEmpty() && visited < 8000; visited++) {
			Node node = open.poll();
			BlockPos pos = node.pos();

			if (pos.distManhattan(target) < closest.distManhattan(target)) closest = pos;
			if (!pos.below().equals(target)
					&& (pos.distManhattan(target) <= 1 || pos.above().distManhattan(target) <= 1)) {
				List<BlockPos> path = pathTo(pos, parent);
				if (!travelling) path.add(target);
				return path;
			}

			for (Direction dir : Direction.Plane.HORIZONTAL) {
				for (int dy = -1; dy <= 1; dy++) {
					BlockPos next = pos.relative(dir).above(dy);
					boolean gap = needsBlock(level, next);
					if (gap && dy != 0) continue; // only bridge on level ground
					int cost = node.cost() + (gap ? 6 : 0) + 1 + Math.abs(dy);
					if (cost >= best.getOrDefault(next, Integer.MAX_VALUE)) continue;
					if (!safeStep(level, next, cache)) continue;
					if (removesFloor(level, pos, next, target, parent)) continue;
					if (blocksToMine(level, pos, next).stream()
							.anyMatch(b -> flow.computeIfAbsent(b, k -> lavaCanFlowTo(level, k)))) continue;
					best.put(next, cost);
					parent.put(next, pos);
					open.add(new Node(next, cost, cost + next.distManhattan(target) * 2));
				}
			}
		}
		// Far destination: go as close as possible, then plan the next section.
		if (start.distManhattan(target) - closest.distManhattan(target) >= 3) {
			return pathTo(closest, parent);
		}
		return List.of();
	}

	private static boolean removesFloor(ClientLevel level, BlockPos from, BlockPos next, BlockPos target,
			Map<BlockPos, BlockPos> parent) {
		if (next.below().equals(target)) return true;
		List<BlockPos> mined = blocksToMine(level, from, next);
		for (BlockPos p = from; p != null; p = parent.get(p)) {
			if (mined.contains(p.below()) || next.below().equals(p) || next.below().equals(p.above())) return true;
		}
		return false;
	}

	// True if removing this block opens a fall of 4 or more, or any fall into lava.
	private static boolean openBelow(ClientLevel level, BlockPos block) {
		for (int depth = 1; depth <= 4; depth++) {
			BlockPos pos = block.below(depth);
			BlockState state = level.getBlockState(pos);
			if (state.getFluidState().is(FluidTags.LAVA)) return true;
			if (state.getFluidState().is(FluidTags.WATER) || !state.getCollisionShape(level, pos).isEmpty()) return false;
		}
		return true;
	}

	private static boolean needsBlock(ClientLevel level, BlockPos feet) {
		return level.getBlockState(feet.below()).getCollisionShape(level, feet.below()).isEmpty();
	}

	private static List<BlockPos> pathTo(BlockPos end, Map<BlockPos, BlockPos> parent) {
		List<BlockPos> path = new ArrayList<>();
		for (BlockPos p = end; p != null; p = parent.get(p)) path.add(p);
		Collections.reverse(path);
		return path;
	}

	// Only the closest exposed lava, so big lakes don't cause lag.
	private void scanHazards(Minecraft client) {
		ClientLevel level = client.level;
		BlockPos feet = client.player.blockPosition();
		List<BlockPos> near = new ArrayList<>();

		for (BlockPos pos : BlockPos.betweenClosed(feet.offset(-5, -4, -5), feet.offset(5, 4, 5))) {
			if (level.getBlockState(pos).getFluidState().is(FluidTags.LAVA) && isExposed(level, pos)) {
				near.add(pos.immutable());
			}
		}

		near.sort(Comparator.comparingDouble((BlockPos p) -> p.distSqr(feet)));
		lava = List.copyOf(near.subList(0, Math.min(24, near.size())));
	}

	private static boolean isExposed(ClientLevel level, BlockPos pos) {
		for (Direction dir : Direction.values()) {
			if (!level.getBlockState(pos.relative(dir)).getFluidState().is(FluidTags.LAVA)) return true;
		}
		return false;
	}

	private static List<BlockPos> scan(Minecraft client) {
		ClientLevel level = client.level;
		List<BlockPos> result = new ArrayList<>();
		int centerX = client.player.chunkPosition().x();
		int centerZ = client.player.chunkPosition().z();

		for (int cx = centerX - RADIUS; cx <= centerX + RADIUS; cx++) {
			for (int cz = centerZ - RADIUS; cz <= centerZ + RADIUS; cz++) {
				LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
				if (chunk == null) continue;

				LevelChunkSection[] sections = chunk.getSections();
				for (int i = 0; i < sections.length; i++) {
					LevelChunkSection section = sections[i];
					// Cheap palette check skips almost every section.
					if (section.hasOnlyAir() || !section.maybeHas(DebrisFinder::isTarget)) continue;

					int baseY = SectionPos.sectionToBlockCoord(level.getMinSectionY() + i);
					for (int x = 0; x < 16; x++) {
						for (int y = 0; y < 16; y++) {
							for (int z = 0; z < 16; z++) {
								if (isTarget(section.getBlockState(x, y, z))) {
									result.add(new BlockPos(
											SectionPos.sectionToBlockCoord(cx) + x,
											baseY + y,
											SectionPos.sectionToBlockCoord(cz) + z));
								}
							}
						}
					}
				}
			}
		}

		return result;
	}

	private static boolean isTarget(BlockState state) {
		return state.is(Blocks.ANCIENT_DEBRIS) || state.is(Blocks.NETHERITE_BLOCK);
	}
}
