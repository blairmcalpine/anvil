package dev.anvil.mod.bridge;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldIdTest {

	@Test
	void foldersThatSanitizeAlikeStaySeparate() {
		assertNotEquals(WorldId.singleplayer("My World").directoryName(), WorldId.singleplayer("My-World").directoryName());
		assertNotEquals(WorldId.singleplayer("a.example").directoryName(), WorldId.multiplayer("a.example").directoryName());
		assertTrue(WorldId.singleplayer("../..\\:*?").directoryName().matches("[A-Za-z0-9._-]+"));
	}

	@Test
	void theSameServerWrittenDifferentlyIsOneWorld() {
		assertEquals(WorldId.multiplayer("play.example.net"), WorldId.multiplayer("Play.Example.net:25565"));
		assertNotEquals(WorldId.multiplayer("play.example.net"), WorldId.multiplayer("play.example.net:25566"));
	}
}
