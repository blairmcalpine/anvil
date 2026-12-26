package dev.anvil.core.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * A folder of conversations, one {@code <id>.json} each with its {@code <id>.jsonl} event log, plus
 * {@code open-tabs.json}. Does blocking file I/O, so callers keep it off the render thread.
 */
public final class SessionDirectory {

	private static final Logger LOG = Logger.getLogger(SessionDirectory.class.getName());
	private static final String OPEN_TABS = "open-tabs.json";
	/** The single snapshot of earlier versions. It is not one of these sessions, so it is left alone. */
	private static final String LEGACY_SNAPSHOT = "latest-session.json";

	/** @param unreadable files that could not be parsed. They are left untouched. */
	public record Loaded(List<SavedSession> sessions, String active, int unreadable) {}

	public record OpenTabs(List<String> ids, String active) {}

	private final Path path;

	public SessionDirectory(Path path) {
		this.path = Objects.requireNonNull(path, "path must not be null");
	}

	public Path path() {
		return path;
	}

	public Path logPath(String id) {
		return path.resolve(id + ".jsonl");
	}

	private Path file(String id) {
		return path.resolve(id + ".json");
	}

	public void save(SavedSession session) throws IOException {
		SessionSnapshotStore.save(file(session.id()), session);
	}

	public SavedSession load(String id) throws IOException {
		return SessionSnapshotStore.loadSession(file(id));
	}

	public void delete(String id) throws IOException {
		Files.deleteIfExists(file(id));
		Files.deleteIfExists(logPath(id));
	}

	/** Every session: those in the open-tabs list in its order, then any others, oldest first. */
	public Loaded loadAll() throws IOException {
		Map<String, Path> files = new LinkedHashMap<>();
		for (Path file : sessionFiles()) {
			String name = file.getFileName().toString();
			files.put(name.substring(0, name.length() - ".json".length()), file);
		}
		OpenTabs open = openTabs();
		List<SavedSession> sessions = new ArrayList<>(files.size());
		int unreadable = 0;
		for (String id : open.ids()) {
			Path file = files.remove(id);
			if (file == null) {
				continue;
			}
			if (!read(file, sessions)) {
				unreadable++;
			}
		}
		List<SavedSession> unlisted = new ArrayList<>();
		for (Path file : files.values()) {
			if (!read(file, unlisted)) {
				unreadable++;
			}
		}
		unlisted.sort(Comparator.comparing(SavedSession::created));
		sessions.addAll(unlisted);
		return new Loaded(List.copyOf(sessions), open.active(), unreadable);
	}

	private static boolean read(Path file, List<SavedSession> into) {
		try {
			into.add(SessionSnapshotStore.loadSession(file));
			return true;
		} catch (IOException e) {
			LOG.log(Level.WARNING, "Skipping unreadable session file " + file, e);
			return false;
		}
	}

	public void saveOpenTabs(OpenTabs tabs) throws IOException {
		if (tabs.ids().isEmpty() && !Files.isDirectory(path)) {
			return;
		}
		JsonObject root = new JsonObject();
		JsonArray ids = new JsonArray();
		tabs.ids().forEach(ids::add);
		root.add("open", ids);
		root.addProperty("active", tabs.active());
		SessionSnapshotStore.writeAtomically(path.resolve(OPEN_TABS), root);
	}

	/** Empty if there is no list or it is damaged; the sessions themselves stay available. */
	public OpenTabs openTabs() {
		Path file = path.resolve(OPEN_TABS);
		if (!Files.exists(file)) {
			return new OpenTabs(List.of(), "");
		}
		try {
			JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
			List<String> ids = new ArrayList<>();
			root.getAsJsonArray("open").forEach(id -> ids.add(id.getAsString()));
			return new OpenTabs(List.copyOf(ids), root.get("active").getAsString());
		} catch (IOException | RuntimeException e) {
			LOG.log(Level.WARNING, "Ignoring unreadable " + file, e);
			return new OpenTabs(List.of(), "");
		}
	}

	private List<Path> sessionFiles() throws IOException {
		if (!Files.isDirectory(path)) {
			return List.of();
		}
		try (Stream<Path> entries = Files.list(path)) {
			return entries.filter(SessionDirectory::isSessionFile).toList();
		}
	}

	private static boolean isSessionFile(Path file) {
		String name = file.getFileName().toString();
		return name.endsWith(".json") && !name.equals(OPEN_TABS) && !name.equals(LEGACY_SNAPSHOT)
				&& Files.isRegularFile(file);
	}
}
