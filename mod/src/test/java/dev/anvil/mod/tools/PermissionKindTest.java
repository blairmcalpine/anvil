package dev.anvil.mod.tools;

import dev.anvil.core.permission.PermissionKind;
import dev.anvil.core.tool.Tool;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PermissionKindTest {

	@Test
	void structuredEditsAreWorldActionsAndRawCommandsAreNot() {
		List<Tool> tools = MinecraftTools.createDefaultRegistry().all();

		assertEquals(List.of("write_region", "fill_box", "clone_region", "build_blueprint"), tools.stream()
				.filter(t -> t.permissionKind() == PermissionKind.WORLD_ACTION)
				.map(Tool::name)
				.collect(Collectors.toList()));
		assertEquals(List.of("run_commands"), tools.stream()
				.filter(t -> t.permissionKind() == PermissionKind.COMMAND)
				.map(Tool::name)
				.collect(Collectors.toList()));
	}
}
