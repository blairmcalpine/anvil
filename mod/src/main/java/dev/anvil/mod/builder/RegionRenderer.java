package dev.anvil.mod.builder;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.Stroke;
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

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

/**
 * Pure-software Java2D isometric renderer that turns any paletted 3D world region into a
 * labeled 2x2 contact sheet (NW / NE / SE / SW views) with optional cutaway {@code cutY}.
 *
 * <p>Gives vision models a free, multi-angle view of any structure in the world—independent of
 * the player's camera—with zero GPU/Chromium overhead.
 */
public final class RegionRenderer {

	private static final int PANEL_W = 480;
	private static final int PANEL_H = 360;
	private static final int SHEET_W = PANEL_W * 2;
	private static final int SHEET_H = PANEL_H * 2;
	private static final float JPEG_QUALITY = 0.85f;
	private static final Color BG_COLOR = new Color(0x1E2530);
	private static final Color LABEL_BG = new Color(0, 0, 0, 160);
	private static final Color GRID_COLOR = new Color(255, 255, 255, 24);

	private RegionRenderer() {}

	public static RenderedSheet renderContactSheet(RegionData data, Integer cutY) throws IOException {
		return renderContactSheet(data, new RenderOptions(cutY, "corners", List.of(), List.of()));
	}

	public static RenderedSheet renderContactSheet(RegionData data, RenderOptions options) throws IOException {
		RenderOptions opts = options != null ? options : new RenderOptions(null, "corners", List.of(), List.of());
		int maxY = opts.cutY() == null ? data.maxY() : Math.min(data.maxY(), Math.max(data.minY(), opts.cutY()));
		int sizeX = data.maxX() - data.minX() + 1;
		int sizeY = maxY - data.minY() + 1;
		int sizeZ = data.maxZ() - data.minZ() + 1;

		int nonAirBlocks = 0;
		Map<String, Integer> counts = new LinkedHashMap<>();
		for (int y = data.minY(); y <= maxY; y++) {
			int dy = y - data.minY();
			for (int z = data.minZ(); z <= data.maxZ(); z++) {
				int dz = z - data.minZ();
				for (int x = data.minX(); x <= data.maxX(); x++) {
					int dx = x - data.minX();
					String base = BlockStateBuilder.stripProperties(data.palette()[data.voxelAt(dx, dy, dz)]);
					if (isAir(base) || GlobMatcher.matchesAny(base, opts.hideGlobs())) {
						continue;
					}
					nonAirBlocks++;
					counts.merge(base, 1, Integer::sum);
				}
			}
		}

		BufferedImage sheet = new BufferedImage(SHEET_W, SHEET_H, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = sheet.createGraphics();
		try {
			g.setColor(BG_COLOR);
			g.fillRect(0, 0, SHEET_W, SHEET_H);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

			String preset = opts.preset() == null ? "overview" : opts.preset().trim().toLowerCase(Locale.ROOT);
			if ("elevations".equals(preset)) {
				renderOrthoElevation(g, data, maxY, Facing.NORTH, 0, 0, "North (-Z) Elevation", opts);
				renderOrthoElevation(g, data, maxY, Facing.EAST, PANEL_W, 0, "East (+X) Elevation", opts);
				renderOrthoElevation(g, data, maxY, Facing.SOUTH, 0, PANEL_H, "South (+Z) Elevation", opts);
				renderOrthoElevation(g, data, maxY, Facing.WEST, PANEL_W, PANEL_H, "West (-X) Elevation", opts);
			} else if ("overview".equals(preset)) {
				renderPanel(g, data, maxY, 0, 0, 0, "SE Iso (+X,+Z)", opts);
				renderPanel(g, data, maxY, 2, PANEL_W, 0, "NW Iso (-X,-Z)", opts);
				renderTopPlan(g, data, maxY, 0, PANEL_H, "Top Plan (N=-Z up, W=-X left)", opts);
				renderOrthoElevation(g, data, maxY, Facing.SOUTH, PANEL_W, PANEL_H, "South (+Z) Elevation", opts);
			} else {
				String[] labels = {"NW (from -X,-Z)", "NE (from +X,-Z)", "SW (from -X,+Z)", "SE (from +X,+Z)"};
				int[] turns = {2, 1, 3, 0};
				int[][] offsets = {{0, 0}, {PANEL_W, 0}, {0, PANEL_H}, {PANEL_W, PANEL_H}};
				for (int i = 0; i < 4; i++) {
					renderPanel(g, data, maxY, turns[i], offsets[i][0], offsets[i][1], labels[i], opts);
				}
			}

			// Subtle divider lines between quadrants.
			g.setColor(new Color(0x3B4554));
			g.drawLine(PANEL_W, 0, PANEL_W, SHEET_H);
			g.drawLine(0, PANEL_H, SHEET_W, PANEL_H);
		} finally {
			g.dispose();
		}

		byte[] jpegBytes = encodeJpeg(sheet);
		List<Map.Entry<String, Integer>> topMaterials = counts.entrySet().stream()
				.sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
				.limit(8)
				.toList();

		return new RenderedSheet(
				SHEET_W,
				SHEET_H,
				sizeX,
				sizeY,
				sizeZ,
				nonAirBlocks,
				jpegBytes.length,
				Base64.getEncoder().encodeToString(jpegBytes),
				topMaterials
		);
	}

	/**
	 * Renders a perspective free-camera view of the region from {@code camera.cx/cy/cz} looking at
	 * {@code camera.tx/ty/tz}. Exposed faces are shaded, back-face culled, and depth-sorted
	 * back-to-front with optional cutaway {@code cutY}, {@code hideGlobs}, and wireframe highlights.
	 */
	public static RenderedImage renderCameraView(RegionData data, CameraOptions camera) throws IOException {
		CameraOptions cam = camera != null
				? camera
				: new CameraOptions(
						data.maxX() + 10,
						data.maxY() + 8,
						data.maxZ() + 10,
						(data.minX() + data.maxX() + 1) * 0.5,
						(data.minY() + data.maxY() + 1) * 0.5,
						(data.minZ() + data.maxZ() + 1) * 0.5,
						55.0,
						800,
						600,
						null,
						List.of(),
						List.of()
				);

		int width = cam.width();
		int height = cam.height();
		int maxY = cam.cutY() == null ? data.maxY() : Math.min(data.maxY(), Math.max(data.minY(), cam.cutY()));
		int sizeX = data.maxX() - data.minX() + 1;
		int sizeY = maxY - data.minY() + 1;
		int sizeZ = data.maxZ() - data.minZ() + 1;

		// Build orthonormal camera basis (right-handed: +X East, +Y Up, +Z South).
		double fx = cam.tx() - cam.cx();
		double fy = cam.ty() - cam.cy();
		double fz = cam.tz() - cam.cz();
		double fLen = Math.sqrt(fx * fx + fy * fy + fz * fz);
		if (fLen < 1e-6) {
			fx = 0.0;
			fy = 0.0;
			fz = -1.0;
		} else {
			fx /= fLen;
			fy /= fLen;
			fz /= fLen;
		}

		// World up; switch reference vector when looking nearly straight up or down.
		double wux = 0.0;
		double wuy = 1.0;
		double wuz = 0.0;
		if (Math.abs(fx * wux + fy * wuy + fz * wuz) > 0.99) {
			wuy = 0.0;
			wuz = 1.0;
		}

		// right = normalize(forward x worldUp)
		double rx = fy * wuz - fz * wuy;
		double ry = fz * wux - fx * wuz;
		double rz = fx * wuy - fy * wux;
		double rLen = Math.sqrt(rx * rx + ry * ry + rz * rz);
		rx /= rLen;
		ry /= rLen;
		rz /= rLen;

		// up = right x forward (unit length)
		double ux = ry * fz - rz * fy;
		double uy = rz * fx - rx * fz;
		double uz = rx * fy - ry * fx;

		double focal = (height * 0.5) / Math.tan(Math.toRadians(cam.fovDeg()) * 0.5);
		double halfW = width * 0.5;
		double halfH = height * 0.5;
		CameraBasis basis = new CameraBasis(
				cam.cx(), cam.cy(), cam.cz(),
				fx, fy, fz,
				rx, ry, rz,
				ux, uy, uz,
				focal, halfW, halfH
		);

		int nonAirBlocks = 0;
		List<ProjectedFace> faces = new ArrayList<>();
		for (int dy = 0; dy < sizeY; dy++) {
			int wy = data.minY() + dy;
			for (int dz = 0; dz < sizeZ; dz++) {
				int wz = data.minZ() + dz;
				for (int dx = 0; dx < sizeX; dx++) {
					int wx = data.minX() + dx;
					String base = BlockStateBuilder.stripProperties(data.palette()[data.voxelAt(dx, dy, dz)]);
					if (isAir(base) || GlobMatcher.matchesAny(base, cam.hideGlobs())) {
						continue;
					}
					nonAirBlocks++;
					Color baseColor = blockColor(base);
					boolean translucent = isTranslucent(base);
					int alpha = translucent ? 140 : 255;

					for (CubeFace face : CUBE_FACES) {
						if (!isExposedForCamera(data, maxY, dx + face.nx, dy + face.ny, dz + face.nz, translucent, cam.hideGlobs())) {
							continue;
						}
						double fcx = wx + face.centerX;
						double fcy = wy + face.centerY;
						double fcz = wz + face.centerZ;
						double vx = fcx - basis.cx;
						double vy = fcy - basis.cy;
						double vz = fcz - basis.cz;
						// Back-face cull: keep only faces oriented toward the camera.
						if (vx * face.nx + vy * face.ny + vz * face.nz >= 0.0) {
							continue;
						}
						Polygon poly = projectQuad(basis, wx, wy, wz, face.corners);
						if (poly == null) {
							continue;
						}
						double distSq = vx * vx + vy * vy + vz * vz;
						faces.add(new ProjectedFace(poly, shade(baseColor, face.shade, alpha), distSq));
					}
				}
			}
		}

		faces.sort((a, b) -> Double.compare(b.distSq, a.distSq));

		BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = image.createGraphics();
		try {
			g.setColor(BG_COLOR);
			g.fillRect(0, 0, width, height);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

			Color edgeColor = new Color(0, 0, 0, 32);
			for (ProjectedFace pf : faces) {
				g.setColor(pf.color);
				g.fillPolygon(pf.polygon);
				g.setColor(edgeColor);
				g.drawPolygon(pf.polygon);
			}

			drawHighlightWireframes(g, basis, cam.highlights());
			drawAxisLegend(g, 14, height - 14);

			String meta = String.format(
					Locale.ROOT,
					"cam(%.1f,%.1f,%.1f) -> (%.1f,%.1f,%.1f) fov=%.0f [%d..%d, %d..%d, %d..%d]",
					cam.cx(), cam.cy(), cam.cz(),
					cam.tx(), cam.ty(), cam.tz(),
					cam.fovDeg(),
					data.minX(), data.maxX(),
					data.minY(), maxY,
					data.minZ(), data.maxZ()
			);
			drawLabelPill(g, 0, 0, meta);
		} finally {
			g.dispose();
		}

		byte[] jpegBytes = encodeJpeg(image);
		return new RenderedImage(
				width,
				height,
				nonAirBlocks,
				jpegBytes.length,
				Base64.getEncoder().encodeToString(jpegBytes)
		);
	}

	private static void renderPanel(
			Graphics2D g,
			RegionData data,
			int maxY,
			int quarterTurns,
			int ox,
			int oy,
			String label,
			RenderOptions opts
	) {
		int sizeX = data.maxX() - data.minX() + 1;
		int sizeY = maxY - data.minY() + 1;
		int sizeZ = data.maxZ() - data.minZ() + 1;
		int rotW = (quarterTurns % 2 == 1) ? sizeZ : sizeX;
		int rotD = (quarterTurns % 2 == 1) ? sizeX : sizeZ;

		// Fit the rotated box comfortably inside PANEL_W x PANEL_H.
		double horizUnits = rotW + rotD;
		double vertUnits = (rotW + rotD) * 0.5 + sizeY * 1.15;
		double tileHalfW = Math.min((PANEL_W - 40.0) / horizUnits, (PANEL_H - 56.0) / Math.max(1.0, vertUnits));
		tileHalfW = Math.max(3.0, Math.min(22.0, tileHalfW));
		double tileHalfH = tileHalfW * 0.5;
		double blockH = tileHalfW * 1.1;

		double centerX = ox + PANEL_W / 2.0 + (rotD - rotW) * tileHalfW * 0.5;
		double topMargin = oy + 32.0 + sizeY * blockH + tileHalfH;

		g.setClip(ox, oy, PANEL_W, PANEL_H);

		// Draw subtle base grid so grounding and floating blocks are immediately obvious.
		g.setColor(GRID_COLOR);
		for (int gx = 0; gx <= rotW; gx++) {
			double x1 = centerX + (gx - 0) * tileHalfW;
			double y1 = topMargin + (gx + 0) * tileHalfH;
			double x2 = centerX + (gx - rotD) * tileHalfW;
			double y2 = topMargin + (gx + rotD) * tileHalfH;
			g.drawLine((int) Math.round(x1), (int) Math.round(y1), (int) Math.round(x2), (int) Math.round(y2));
		}
		for (int gz = 0; gz <= rotD; gz++) {
			double x1 = centerX + (0 - gz) * tileHalfW;
			double y1 = topMargin + (0 + gz) * tileHalfH;
			double x2 = centerX + (rotW - gz) * tileHalfW;
			double y2 = topMargin + (rotW + gz) * tileHalfH;
			g.drawLine((int) Math.round(x1), (int) Math.round(y1), (int) Math.round(x2), (int) Math.round(y2));
		}

		// Painter's algorithm: back-to-front in rotated (rx + rz), bottom-to-top in ry.
		for (int ry = 0; ry < sizeY; ry++) {
			for (int sum = 0; sum <= (rotW - 1) + (rotD - 1); sum++) {
				for (int rx = 0; rx < rotW; rx++) {
					int rz = sum - rx;
					if (rz < 0 || rz >= rotD) {
						continue;
					}
					int[] src = unrotateCoordCw(rx, rz, sizeX, sizeZ, quarterTurns);
					String sig = data.palette()[data.voxelAt(src[0], ry, src[1])];
					String base = BlockStateBuilder.stripProperties(sig);
					if (isAir(base) || GlobMatcher.matchesAny(base, opts.hideGlobs())) {
						continue;
					}

					Color baseColor = blockColor(base);
					int alpha = isTranslucent(base) ? 140 : 255;
					double sx = centerX + (rx - rz) * tileHalfW;
					double sy = topMargin + (rx + rz) * tileHalfH - ry * blockH;

					if (base.endsWith("_stairs")) {
						drawStair(g, sx, sy, tileHalfW, tileHalfH, blockH, sig, quarterTurns, baseColor, alpha);
						continue;
					}
					if (base.endsWith("_slab") && !sig.contains("type=double")) {
						double h0 = sig.contains("type=top") ? 0.5 : 0.0;
						double h1 = sig.contains("type=top") ? 1.0 : 0.5;
						drawSubBox(g, sx, sy, tileHalfW, tileHalfH, blockH, 0.0, 1.0, 0.0, 1.0, h0, h1, baseColor, alpha);
						continue;
					}
					if (base.endsWith("_fence") || base.endsWith("_wall")) {
						drawSubBox(g, sx, sy, tileHalfW, tileHalfH, blockH, 0.35, 0.65, 0.35, 0.65, 0.0, 1.0, baseColor, alpha);
						continue;
					}
					if (base.endsWith("_door")) {
						Facing df = BlockStateBuilder.extractFacing(
								BlockStateBuilder.rotateStateCw(sig, quarterTurns),
								Facing.SOUTH
						);
						drawDoorPanel(g, sx, sy, tileHalfW, tileHalfH, blockH, df, baseColor, alpha);
						continue;
					}

					boolean drawTop = isExposed(data, maxY, src[0], ry + 1, src[1], opts.hideGlobs());
					boolean drawLeft = isExposedRotated(data, maxY, rx, ry, rz + 1, sizeX, sizeZ, quarterTurns, opts.hideGlobs());
					boolean drawRight = isExposedRotated(data, maxY, rx + 1, ry, rz, sizeX, sizeZ, quarterTurns, opts.hideGlobs());
					double yTop = sy - blockH;

					if (drawTop) {
						drawTopFace(g, sx, yTop, tileHalfW, tileHalfH, shade(baseColor, 1.0, alpha));
					}
					if (drawLeft) {
						drawLeftFace(g, sx, yTop, tileHalfW, tileHalfH, blockH, shade(baseColor, 0.80, alpha));
					}
					if (drawRight) {
						drawRightFace(g, sx, yTop, tileHalfW, tileHalfH, blockH, shade(baseColor, 0.62, alpha));
					}
				}
			}
		}

		// World RGB axis triad anchored in bottom-left corner of the panel (+X red, +Y green, +Z blue).
		drawAxisLegend(g, ox + 12, oy + PANEL_H - 12);

		// Quadrant label pill.
		g.setClip(null);
		g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
		int labelW = g.getFontMetrics().stringWidth(label) + 12;
		g.setColor(LABEL_BG);
		g.fillRoundRect(ox + 8, oy + 8, labelW, 20, 6, 6);
		g.setColor(Color.WHITE);
		g.drawString(label, ox + 14, oy + 22);
	}

	private static void renderTopPlan(
			Graphics2D g,
			RegionData data,
			int maxY,
			int ox,
			int oy,
			String label,
			RenderOptions opts
	) {
		int sizeX = data.maxX() - data.minX() + 1;
		int sizeZ = data.maxZ() - data.minZ() + 1;
		int sizeY = maxY - data.minY() + 1;
		int cell = Math.max(1, Math.min((PANEL_W - 48) / sizeX, (PANEL_H - 64) / sizeZ));
		int startX = ox + (PANEL_W - sizeX * cell) / 2;
		int startY = oy + 36 + (PANEL_H - 52 - sizeZ * cell) / 2;

		g.setClip(ox, oy, PANEL_W, PANEL_H);
		for (int dz = 0; dz < sizeZ; dz++) {
			for (int dx = 0; dx < sizeX; dx++) {
				for (int dy = sizeY - 1; dy >= 0; dy--) {
					String sig = data.palette()[data.voxelAt(dx, dy, dz)];
					String base = BlockStateBuilder.stripProperties(sig);
					if (isAir(base) || GlobMatcher.matchesAny(base, opts.hideGlobs())) {
						continue;
					}
					double heightShade = 0.68 + 0.32 * ((double) dy / Math.max(1, sizeY - 1));
					g.setColor(shade(blockColor(base), heightShade, 255));
					g.fillRect(startX + dx * cell, startY + dz * cell, cell, cell);
					break;
				}
				g.setColor(new Color(0, 0, 0, 40));
				g.drawRect(startX + dx * cell, startY + dz * cell, cell, cell);
			}
		}
		// Highlight boxes in top plan.
		g.setColor(new Color(0xFF33CC));
		for (HighlightBox hb : opts.highlights()) {
			int hx1 = Math.max(data.minX(), hb.minX()) - data.minX();
			int hx2 = Math.min(data.maxX(), hb.maxX()) - data.minX();
			int hz1 = Math.max(data.minZ(), hb.minZ()) - data.minZ();
			int hz2 = Math.min(data.maxZ(), hb.maxZ()) - data.minZ();
			if (hx1 <= hx2 && hz1 <= hz2) {
				g.drawRect(startX + hx1 * cell, startY + hz1 * cell, (hx2 - hx1 + 1) * cell, (hz2 - hz1 + 1) * cell);
			}
		}
		g.setClip(null);
		drawLabelPill(g, ox, oy, label + " [x=" + data.minX() + ".." + data.maxX() + ", z=" + data.minZ() + ".." + data.maxZ() + "]");
	}

	private static void renderOrthoElevation(
			Graphics2D g,
			RegionData data,
			int maxY,
			Facing viewFrom,
			int ox,
			int oy,
			String label,
			RenderOptions opts
	) {
		int sizeX = data.maxX() - data.minX() + 1;
		int sizeY = maxY - data.minY() + 1;
		int sizeZ = data.maxZ() - data.minZ() + 1;
		boolean alongX = viewFrom == Facing.NORTH || viewFrom == Facing.SOUTH;
		int cols = alongX ? sizeX : sizeZ;
		int depth = alongX ? sizeZ : sizeX;
		int cell = Math.max(1, Math.min((PANEL_W - 64) / cols, (PANEL_H - 64) / sizeY));
		int startX = ox + 36 + (PANEL_W - 52 - cols * cell) / 2;
		int startY = oy + 36 + (PANEL_H - 52 - sizeY * cell) / 2;

		g.setClip(ox, oy, PANEL_W, PANEL_H);
		for (int dy = 0; dy < sizeY; dy++) {
			int py = startY + (sizeY - 1 - dy) * cell;
			for (int c = 0; c < cols; c++) {
				for (int d = 0; d < depth; d++) {
					int dx;
					int dz;
					switch (viewFrom) {
						case SOUTH -> {
							dx = c;
							dz = sizeZ - 1 - d;
						}
						case NORTH -> {
							dx = sizeX - 1 - c;
							dz = d;
						}
						case EAST -> {
							dx = sizeX - 1 - d;
							dz = sizeZ - 1 - c;
						}
						default -> {
							dx = d;
							dz = c;
						}
					}
					String base = BlockStateBuilder.stripProperties(data.palette()[data.voxelAt(dx, dy, dz)]);
					if (isAir(base) || GlobMatcher.matchesAny(base, opts.hideGlobs())) {
						continue;
					}
					double depthShade = 1.0 - 0.35 * ((double) d / Math.max(1, depth - 1));
					g.setColor(shade(blockColor(base), depthShade, 255));
					g.fillRect(startX + c * cell, py, cell, cell);
					g.setColor(new Color(0, 0, 0, 35));
					g.drawRect(startX + c * cell, py, cell, cell);
					break;
				}
			}
			// Y-ruler tick every 2 blocks on left margin.
			int worldY = data.minY() + dy;
			if (dy == 0 || dy == sizeY - 1 || worldY % 2 == 0) {
				g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 9));
				g.setColor(new Color(220, 226, 236));
				g.drawString(String.valueOf(worldY), ox + 8, py + cell - 1);
			}
		}
		// Highlight boxes in orthographic elevation view.
		g.setColor(new Color(0xFF33CC));
		for (HighlightBox hb : opts.highlights()) {
			int hy1 = Math.max(data.minY(), hb.minY()) - data.minY();
			int hy2 = Math.min(maxY, hb.maxY()) - data.minY();
			int hc1 = alongX
					? (viewFrom == Facing.SOUTH
							? Math.max(data.minX(), hb.minX()) - data.minX()
							: data.maxX() - Math.min(data.maxX(), hb.maxX()))
					: (viewFrom == Facing.EAST
							? data.maxZ() - Math.min(data.maxZ(), hb.maxZ())
							: Math.max(data.minZ(), hb.minZ()) - data.minZ());
			int hc2 = alongX
					? (viewFrom == Facing.SOUTH
							? Math.min(data.maxX(), hb.maxX()) - data.minX()
							: data.maxX() - Math.max(data.minX(), hb.minX()))
					: (viewFrom == Facing.EAST
							? data.maxZ() - Math.max(data.minZ(), hb.minZ())
							: Math.min(data.maxZ(), hb.maxZ()) - data.minZ());
			if (hy1 <= hy2 && hc1 <= hc2) {
				int rectY = startY + (sizeY - 1 - hy2) * cell;
				g.drawRect(startX + hc1 * cell, rectY, (hc2 - hc1 + 1) * cell, (hy2 - hy1 + 1) * cell);
			}
		}
		g.setClip(null);
		drawLabelPill(g, ox, oy, label);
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

	private static boolean isExposed(RegionData data, int maxY, int dx, int dy, int dz, List<String> hideGlobs) {
		int sizeX = data.maxX() - data.minX() + 1;
		int sizeY = maxY - data.minY() + 1;
		int sizeZ = data.maxZ() - data.minZ() + 1;
		if (dx < 0 || dx >= sizeX || dy < 0 || dy >= sizeY || dz < 0 || dz >= sizeZ) {
			return true;
		}
		String neighbor = BlockStateBuilder.stripProperties(data.palette()[data.voxelAt(dx, dy, dz)]);
		return isAir(neighbor) || isTranslucent(neighbor) || GlobMatcher.matchesAny(neighbor, hideGlobs);
	}

	private static boolean isExposedRotated(
			RegionData data,
			int maxY,
			int rx,
			int ry,
			int rz,
			int sizeX,
			int sizeZ,
			int quarterTurns,
			List<String> hideGlobs
	) {
		int rotW = (quarterTurns % 2 == 1) ? sizeZ : sizeX;
		int rotD = (quarterTurns % 2 == 1) ? sizeX : sizeZ;
		if (rx < 0 || rx >= rotW || rz < 0 || rz >= rotD) {
			return true;
		}
		int[] src = unrotateCoordCw(rx, rz, sizeX, sizeZ, quarterTurns);
		return isExposed(data, maxY, src[0], ry, src[1], hideGlobs);
	}

	private static int[] unrotateCoordCw(int rx, int rz, int sizeX, int sizeZ, int quarterTurns) {
		return switch (Math.floorMod(quarterTurns, 4)) {
			case 1 -> new int[]{rz, sizeZ - 1 - rx};
			case 2 -> new int[]{sizeX - 1 - rx, sizeZ - 1 - rz};
			case 3 -> new int[]{sizeX - 1 - rz, rx};
			default -> new int[]{rx, rz};
		};
	}

	private static void drawStair(
			Graphics2D g,
			double sx,
			double sy,
			double hw,
			double hh,
			double bh,
			String sig,
			int quarterTurns,
			Color color,
			int alpha
	) {
		String rotated = BlockStateBuilder.rotateStateCw(sig, quarterTurns);
		Facing tallSide = BlockStateBuilder.extractFacing(rotated, Facing.NORTH);
		boolean inverted = rotated.contains("half=top");

		double slabH0 = inverted ? 0.5 : 0.0;
		double slabH1 = inverted ? 1.0 : 0.5;
		double stepH0 = inverted ? 0.0 : 0.5;
		double stepH1 = inverted ? 0.5 : 1.0;

		double u0 = tallSide == Facing.EAST ? 0.5 : 0.0;
		double u1 = tallSide == Facing.WEST ? 0.5 : 1.0;
		double v0 = tallSide == Facing.SOUTH ? 0.5 : 0.0;
		double v1 = tallSide == Facing.NORTH ? 0.5 : 1.0;

		if (inverted) {
			// Draw lower riser first, then top slab cap over it.
			drawSubBox(g, sx, sy, hw, hh, bh, u0, u1, v0, v1, stepH0, stepH1, color, alpha);
			drawSubBox(g, sx, sy, hw, hh, bh, 0.0, 1.0, 0.0, 1.0, slabH0, slabH1, color, alpha);
		} else {
			// Draw bottom slab first, then tall riser half on the facing side.
			drawSubBox(g, sx, sy, hw, hh, bh, 0.0, 1.0, 0.0, 1.0, slabH0, slabH1, color, alpha);
			drawSubBox(g, sx, sy, hw, hh, bh, u0, u1, v0, v1, stepH0, stepH1, color, alpha);
		}
	}

	private static void drawDoorPanel(
			Graphics2D g,
			double sx,
			double sy,
			double hw,
			double hh,
			double bh,
			Facing facing,
			Color color,
			int alpha
	) {
		double t = 0.2;
		double u0 = facing == Facing.EAST ? 1.0 - t : 0.0;
		double u1 = facing == Facing.WEST ? t : 1.0;
		double v0 = facing == Facing.SOUTH ? 1.0 - t : 0.0;
		double v1 = facing == Facing.NORTH ? t : 1.0;
		drawSubBox(g, sx, sy, hw, hh, bh, u0, u1, v0, v1, 0.0, 1.0, color, alpha);
	}

	/**
	 * Draws an axis-aligned sub-box inside a voxel using local coordinates:
	 * {@code u} in [0..1] along +rx, {@code v} in [0..1] along +rz, {@code h} in [0..1] upward.
	 */
	private static void drawSubBox(
			Graphics2D g,
			double sx,
			double sy,
			double hw,
			double hh,
			double bh,
			double u0,
			double u1,
			double v0,
			double v1,
			double h0,
			double h1,
			Color base,
			int alpha
	) {
		// Corner helper centered around voxel center (u=0.5, v=0.5).
		double px00 = sx + ((u0 - 0.5) - (v0 - 0.5)) * hw;
		double py00 = sy + ((u0 - 0.5) + (v0 - 0.5)) * hh;
		double px10 = sx + ((u1 - 0.5) - (v0 - 0.5)) * hw;
		double py10 = sy + ((u1 - 0.5) + (v0 - 0.5)) * hh;
		double px11 = sx + ((u1 - 0.5) - (v1 - 0.5)) * hw;
		double py11 = sy + ((u1 - 0.5) + (v1 - 0.5)) * hh;
		double px01 = sx + ((u0 - 0.5) - (v1 - 0.5)) * hw;
		double py01 = sy + ((u0 - 0.5) + (v1 - 0.5)) * hh;

		double yBot = h0 * bh;
		double yTop = h1 * bh;

		// Top face.
		Polygon top = new Polygon(
				new int[]{r(px00), r(px10), r(px11), r(px01)},
				new int[]{r(py00 - yTop), r(py10 - yTop), r(py11 - yTop), r(py01 - yTop)},
				4
		);
		g.setColor(shade(base, 1.0, alpha));
		g.fillPolygon(top);
		g.setColor(new Color(0, 0, 0, 36));
		g.drawPolygon(top);

		// Left face (v = v1).
		Polygon left = new Polygon(
				new int[]{r(px01), r(px11), r(px11), r(px01)},
				new int[]{r(py01 - yTop), r(py11 - yTop), r(py11 - yBot), r(py01 - yBot)},
				4
		);
		g.setColor(shade(base, 0.80, alpha));
		g.fillPolygon(left);

		// Right face (u = u1).
		Polygon right = new Polygon(
				new int[]{r(px11), r(px10), r(px10), r(px11)},
				new int[]{r(py11 - yTop), r(py10 - yTop), r(py10 - yBot), r(py11 - yBot)},
				4
		);
		g.setColor(shade(base, 0.62, alpha));
		g.fillPolygon(right);
	}

	private static void drawTopFace(Graphics2D g, double sx, double yTop, double hw, double hh, Color c) {
		Polygon p = new Polygon(
				new int[]{r(sx), r(sx + hw), r(sx), r(sx - hw)},
				new int[]{r(yTop - hh), r(yTop), r(yTop + hh), r(yTop)},
				4
		);
		g.setColor(c);
		g.fillPolygon(p);
		g.setColor(new Color(0, 0, 0, 32));
		g.drawPolygon(p);
	}

	private static void drawLeftFace(Graphics2D g, double sx, double yTop, double hw, double hh, double h, Color c) {
		Polygon p = new Polygon(
				new int[]{r(sx - hw), r(sx), r(sx), r(sx - hw)},
				new int[]{r(yTop), r(yTop + hh), r(yTop + hh + h), r(yTop + h)},
				4
		);
		g.setColor(c);
		g.fillPolygon(p);
	}

	private static void drawRightFace(Graphics2D g, double sx, double yTop, double hw, double hh, double h, Color c) {
		Polygon p = new Polygon(
				new int[]{r(sx), r(sx + hw), r(sx + hw), r(sx)},
				new int[]{r(yTop + hh), r(yTop), r(yTop + h), r(yTop + hh + h)},
				4
		);
		g.setColor(c);
		g.fillPolygon(p);
	}

	private static int r(double v) {
		return (int) Math.round(v);
	}

	private static Color shade(Color base, double factor, int alpha) {
		return new Color(
				Math.max(0, Math.min(255, (int) Math.round(base.getRed() * factor))),
				Math.max(0, Math.min(255, (int) Math.round(base.getGreen() * factor))),
				Math.max(0, Math.min(255, (int) Math.round(base.getBlue() * factor))),
				alpha
		);
	}

	private static boolean isAir(String id) {
		return "air".equals(id) || "cave_air".equals(id) || "void_air".equals(id);
	}

	private static boolean isTranslucent(String id) {
		return id.contains("glass") || id.contains("water") || id.contains("ice");
	}

	private static Color blockColor(String rawId) {
		String id = rawId.toLowerCase(Locale.ROOT);
		if (id.contains("spruce")) {
			return id.contains("log") ? new Color(0x3B2611) : new Color(0x735430);
		}
		if (id.contains("dark_oak")) {
			return id.contains("log") ? new Color(0x342111) : new Color(0x432B14);
		}
		if (id.contains("birch")) {
			return id.contains("log") ? new Color(0xD8D4CC) : new Color(0xC0AF79);
		}
		if (id.contains("oak")) {
			return id.contains("log") ? new Color(0x6C5131) : new Color(0xA2824E);
		}
		if (id.contains("cherry")) {
			return new Color(0xE2B2AC);
		}
		if (id.contains("deepslate")) {
			return new Color(0x48484D);
		}
		if (id.contains("cobblestone") || id.contains("andesite") || id.contains("gravel")) {
			return new Color(0x7F7F7F);
		}
		if (id.contains("stone_brick")) {
			return new Color(0x7A7A7A);
		}
		if (id.contains("stone")) {
			return new Color(0x888888);
		}
		if (id.contains("brick")) {
			return new Color(0x966153);
		}
		if (id.contains("glass")) {
			return new Color(0x9BD2F0);
		}
		if (id.contains("water")) {
			return new Color(0x3B6EE0);
		}
		if (id.contains("lava")) {
			return new Color(0xE86A17);
		}
		if (id.contains("grass_block")) {
			return new Color(0x6AA84F);
		}
		if (id.contains("leaves")) {
			return new Color(0x4C8C3A);
		}
		if (id.contains("dirt") || id.contains("mud")) {
			return new Color(0x866043);
		}
		if (id.contains("sandstone") || id.contains("sand")) {
			return new Color(0xDCCFA3);
		}
		if (id.contains("lantern") || id.contains("glowstone") || id.contains("torch")) {
			return new Color(0xF6D365);
		}
		if (id.contains("door") || id.contains("fence") || id.contains("trapdoor")) {
			return new Color(0x926D44);
		}
		if (id.contains("white") || id.contains("quartz") || id.contains("snow") || id.contains("calcite")) {
			return new Color(0xE6E4DF);
		}
		if (id.contains("black") || id.contains("obsidian")) {
			return new Color(0x282633);
		}
		if (id.contains("red")) {
			return new Color(0xA63636);
		}
		if (id.contains("blue")) {
			return new Color(0x3C5DA6);
		}
		// Deterministic pleasant fallback color for any unmapped block ID.
		int hash = id.hashCode();
		int r = 90 + Math.abs(hash % 110);
		int gr = 90 + Math.abs((hash / 7) % 110);
		int b = 90 + Math.abs((hash / 13) % 110);
		return new Color(r, gr, b);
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

	private static final double NEAR_PLANE = 0.1;
	private static final Color HIGHLIGHT_COLOR = new Color(0xFF33CC);

	private static final CubeFace[] CUBE_FACES = {
		// +Y top
		new CubeFace(0, 1, 0, 0.5, 1.0, 0.5, 1.0,
				new double[][]{{0, 1, 0}, {1, 1, 0}, {1, 1, 1}, {0, 1, 1}}),
		// -Y bottom
		new CubeFace(0, -1, 0, 0.5, 0.0, 0.5, 0.48,
				new double[][]{{0, 0, 1}, {1, 0, 1}, {1, 0, 0}, {0, 0, 0}}),
		// +X east
		new CubeFace(1, 0, 0, 1.0, 0.5, 0.5, 0.70,
				new double[][]{{1, 0, 0}, {1, 0, 1}, {1, 1, 1}, {1, 1, 0}}),
		// -X west
		new CubeFace(-1, 0, 0, 0.0, 0.5, 0.5, 0.62,
				new double[][]{{0, 0, 1}, {0, 0, 0}, {0, 1, 0}, {0, 1, 1}}),
		// +Z south
		new CubeFace(0, 0, 1, 0.5, 0.5, 1.0, 0.84,
				new double[][]{{0, 0, 1}, {1, 0, 1}, {1, 1, 1}, {0, 1, 1}}),
		// -Z north
		new CubeFace(0, 0, -1, 0.5, 0.5, 0.0, 0.76,
				new double[][]{{1, 0, 0}, {0, 0, 0}, {0, 1, 0}, {1, 1, 0}})
	};

	private static final int[][] BOX_EDGES = {
		{0, 1}, {1, 2}, {2, 3}, {3, 0},
		{4, 5}, {5, 6}, {6, 7}, {7, 4},
		{0, 4}, {1, 5}, {2, 6}, {3, 7}
	};

	private static boolean isExposedForCamera(
			RegionData data,
			int maxY,
			int dx,
			int dy,
			int dz,
			boolean selfTranslucent,
			List<String> hideGlobs
	) {
		int sizeX = data.maxX() - data.minX() + 1;
		int sizeY = maxY - data.minY() + 1;
		int sizeZ = data.maxZ() - data.minZ() + 1;
		if (dx < 0 || dx >= sizeX || dy < 0 || dy >= sizeY || dz < 0 || dz >= sizeZ) {
			return true;
		}
		String neighbor = BlockStateBuilder.stripProperties(data.palette()[data.voxelAt(dx, dy, dz)]);
		if (isAir(neighbor) || GlobMatcher.matchesAny(neighbor, hideGlobs)) {
			return true;
		}
		return !selfTranslucent && isTranslucent(neighbor);
	}

	private static Polygon projectQuad(CameraBasis b, int wx, int wy, int wz, double[][] corners) {
		int[] xs = new int[4];
		int[] ys = new int[4];
		for (int i = 0; i < 4; i++) {
			double dx = (wx + corners[i][0]) - b.cx;
			double dy = (wy + corners[i][1]) - b.cy;
			double dz = (wz + corners[i][2]) - b.cz;
			double vz = dx * b.fx + dy * b.fy + dz * b.fz;
			if (vz <= NEAR_PLANE) {
				return null;
			}
			double vx = dx * b.rx + dy * b.ry + dz * b.rz;
			double vy = dx * b.ux + dy * b.uy + dz * b.uz;
			xs[i] = r(b.halfW + (vx / vz) * b.focal);
			ys[i] = r(b.halfH - (vy / vz) * b.focal);
		}
		return new Polygon(xs, ys, 4);
	}

	private static void drawHighlightWireframes(Graphics2D g, CameraBasis b, List<HighlightBox> highlights) {
		if (highlights == null || highlights.isEmpty()) {
			return;
		}
		Stroke prev = g.getStroke();
		g.setStroke(new BasicStroke(2.0f));
		g.setColor(HIGHLIGHT_COLOR);
		for (HighlightBox hb : highlights) {
			double x0 = hb.minX();
			double y0 = hb.minY();
			double z0 = hb.minZ();
			double x1 = hb.maxX() + 1.0;
			double y1 = hb.maxY() + 1.0;
			double z1 = hb.maxZ() + 1.0;
			double[][] pts = {
				{x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}, {x0, y0, z1},
				{x0, y1, z0}, {x1, y1, z0}, {x1, y1, z1}, {x0, y1, z1}
			};
			for (int[] edge : BOX_EDGES) {
				double[] p1 = pts[edge[0]];
				double[] p2 = pts[edge[1]];
				double zA = (p1[0] - b.cx) * b.fx + (p1[1] - b.cy) * b.fy + (p1[2] - b.cz) * b.fz;
				double zB = (p2[0] - b.cx) * b.fx + (p2[1] - b.cy) * b.fy + (p2[2] - b.cz) * b.fz;
				if (zA <= NEAR_PLANE && zB <= NEAR_PLANE) {
					continue;
				}
				double xA = (p1[0] - b.cx) * b.rx + (p1[1] - b.cy) * b.ry + (p1[2] - b.cz) * b.rz;
				double yA = (p1[0] - b.cx) * b.ux + (p1[1] - b.cy) * b.uy + (p1[2] - b.cz) * b.uz;
				double xB = (p2[0] - b.cx) * b.rx + (p2[1] - b.cy) * b.ry + (p2[2] - b.cz) * b.rz;
				double yB = (p2[0] - b.cx) * b.ux + (p2[1] - b.cy) * b.uy + (p2[2] - b.cz) * b.uz;
				// Clip edge against the camera near plane so close-up highlights don't vanish.
				if (zA <= NEAR_PLANE) {
					double t = (NEAR_PLANE - zA) / (zB - zA);
					xA += t * (xB - xA);
					yA += t * (yB - yA);
					zA = NEAR_PLANE;
				} else if (zB <= NEAR_PLANE) {
					double t = (NEAR_PLANE - zB) / (zA - zB);
					xB += t * (xA - xB);
					yB += t * (yA - yB);
					zB = NEAR_PLANE;
				}
				g.drawLine(
						r(b.halfW + (xA / zA) * b.focal),
						r(b.halfH - (yA / zA) * b.focal),
						r(b.halfW + (xB / zB) * b.focal),
						r(b.halfH - (yB / zB) * b.focal)
				);
			}
		}
		g.setStroke(prev);
	}

	private record CubeFace(
			int nx,
			int ny,
			int nz,
			double centerX,
			double centerY,
			double centerZ,
			double shade,
			double[][] corners
	) {}

	private record CameraBasis(
			double cx,
			double cy,
			double cz,
			double fx,
			double fy,
			double fz,
			double rx,
			double ry,
			double rz,
			double ux,
			double uy,
			double uz,
			double focal,
			double halfW,
			double halfH
	) {}

	private record ProjectedFace(Polygon polygon, Color color, double distSq) {}

	public record RegionData(
			int minX,
			int minY,
			int minZ,
			int maxX,
			int maxY,
			int maxZ,
			String[] palette,
			int[] voxels
	) {
		int voxelAt(int dx, int dy, int dz) {
			int sizeX = maxX - minX + 1;
			int sizeZ = maxZ - minZ + 1;
			return voxels[(dy * sizeZ + dz) * sizeX + dx];
		}
	}

	public record HighlightBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {}

	public record RenderOptions(
			Integer cutY,
			String preset,
			List<String> hideGlobs,
			List<HighlightBox> highlights
	) {
		public RenderOptions {
			hideGlobs = hideGlobs == null ? List.of() : List.copyOf(hideGlobs);
			highlights = highlights == null ? List.of() : List.copyOf(highlights);
		}
	}

	public record CameraOptions(
			double cx,
			double cy,
			double cz,
			double tx,
			double ty,
			double tz,
			double fovDeg,
			int width,
			int height,
			Integer cutY,
			List<String> hideGlobs,
			List<HighlightBox> highlights
	) {
		public CameraOptions {
			fovDeg = Double.isFinite(fovDeg) ? Math.max(25.0, Math.min(100.0, fovDeg)) : 55.0;
			width = Math.max(320, Math.min(1280, width));
			height = Math.max(320, Math.min(1280, height));
			hideGlobs = hideGlobs == null ? List.of() : List.copyOf(hideGlobs);
			highlights = highlights == null ? List.of() : List.copyOf(highlights);
		}
	}

	public record RenderedImage(
			int width,
			int height,
			int nonAirBlocks,
			int rawByteCount,
			String base64
	) {}

	public record RenderedSheet(
			int width,
			int height,
			int sizeX,
			int sizeY,
			int sizeZ,
			int nonAirBlocks,
			int rawByteCount,
			String base64,
			List<Map.Entry<String, Integer>> topMaterials
	) {}
}
