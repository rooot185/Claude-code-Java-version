package com.rooot.agent.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SkillLoaderTest {
    @TempDir Path root;

    @Test
    void projectSkillOverridesUserAndBuiltinAndRendersArguments() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path home = Files.createDirectory(root.resolve("home"));
        Path userSkills = Files.createDirectories(home.resolve(".rooot/skills/review"));
        Files.writeString(userSkills.resolve("SKILL.md"), "---\ndescription: user\n---\nuser $ARGUMENTS\n");
        Path projectSkills = Files.createDirectories(workspace.resolve(".rooot/skills"));
        Files.writeString(projectSkills.resolve("review.md"),
                "---\ndescription: project\nallowed_tools:\n  - read_file\n---\nreview $ARGUMENTS\n");
        SkillLoader loader = new SkillLoader(workspace, home);
        var skill = loader.resolve("review");
        assertEquals("project", skill.description());
        assertEquals("review src", skill.render("src"));
        assertEquals(Set.of("read_file"), skill.allowedTools());
        Files.delete(projectSkills.resolve("review.md"));
        assertEquals("user", loader.resolve("review").description());
        Files.delete(userSkills.resolve("SKILL.md"));
        assertEquals("审查代码", loader.resolve("review").description());
        assertNull(loader.resolve("../review"));
        assertFalse(loader.resolve("review").allowedTools().contains("write_file"));
    }
}
