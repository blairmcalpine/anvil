package dev.anvil.core.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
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

	public record Summary(String id, String title, Instant updated, int messageCount) {}

	/** @param unreadable files that could not be parsed. They are left untouched. */
	public record Listing(List<Summary> sessions, int unreadable) {}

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

	public boolean contains(String id) {
		return Files.exists(file(id));
	}

	public void delete(String id) throws IOException {
		Files.deleteIfExists(file(id));
		Files.deleteIfExists(logPath(id));
	}

	/** Newest first. */
	public Listing list() throws IOException {
		List<Path> files = sessionFiles();
		List<Summary> sessions = new ArrayList<>(files.size());
		int unreadable = 0;
		for (Path file : files) {
			try {
				SavedSession s = SessionSnapshotStore.loadSession(file);
				sessions.add(new Summary(s.id(), s.title(), s.updated(), s.messages().size()));
			} catch (IOException e) {
				LOG.log(Level.WARNING, "Skipping unreadable session file " + file, e);
				unreadable++;
			}
		}
		sessions.sort(Comparator.comparing(Summary::updated).reversed());
		return new Listing(List.copyOf(sessions), unreadable);
	}

	/** Deletes the oldest sessions beyond {@code max}, never one named in {@code keep}. */
	public void prune(int max, Set<String> keep) throws IOException {
		// Counting names is cheap; reading every file is only worth it once there are too many.
		if (sessionFiles().size() <= max) {
			return;
		}
		List<Summary> sessions = list().sessions();
		int excess = sessions.size() - max;
		for (int i = sessions.size() - 1; i >= 0 && excess > 0; i--) {
			if (!keep.contains(sessions.get(i).id())) {
				delete(sessions.get(i).id());
				excess--;
			}
		}
	}

	/** Moves a snapshot from outside this folder in, byte for byte, under a new id. Does nothing if absent. */
	public void adopt(Path snapshot) throws IOException {
		if (!Files.exists(snapshot)) {
			return;
		}
		Files.createDirectories(path);
		try {
			Files.move(snapshot, file(UUID.randomUUID().toString()), StandardCopyOption.ATOMIC_MOVE);
		} catch (NoSuchFileException e) {
			LOG.log(Level.FINE, "Snapshot already moved: " + snapshot, e);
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
		return name.endsWith(".json") && !name.equals(OPEN_TABS);
	}
}
