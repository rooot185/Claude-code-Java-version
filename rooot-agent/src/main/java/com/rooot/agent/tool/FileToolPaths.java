package com.rooot.agent.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** 文件工具共用路径规则；这是应用层约束，不是系统级沙箱。 */
final class FileToolPaths {
    private final Path root;

    FileToolPaths(Path workspace) throws IOException {
        root = workspace.toRealPath();
    }

    Path root() { return root; }

    Path relative(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }
        Path path = Path.of(value);
        if (path.isAbsolute() || path.getRoot() != null) {
            throw new IllegalArgumentException("只允许相对于工作目录的路径");
        }
        for (Path component : path) {
            if ("..".equals(component.toString())) {
                throw new IllegalArgumentException("路径不能包含 ..");
            }
        }
        Path normalized = path.normalize();
        if (!root.resolve(normalized).normalize().startsWith(root)) {
            throw new IllegalArgumentException("路径超出工作目录");
        }
        return normalized;
    }

    Path existing(String value) throws IOException {
        Path actual = root.resolve(relative(value)).toRealPath();
        if (!actual.startsWith(root)) {
            throw new IllegalArgumentException("路径链接指向工作目录之外");
        }
        return actual;
    }

    /** 检查每一级父目录，避免创建目录时跟随指向工作区外部的链接。 */
    Path writableFile(String value) throws IOException {
        Path relative = relative(value);
        Path filename = relative.getFileName();
        if (filename == null || relative.toString().isBlank() || ".".equals(relative.toString())) {
            throw new IllegalArgumentException("写入路径必须指向文件");
        }
        Path current = root;
        Path parent = relative.getParent();
        if (parent != null) {
            for (Path component : parent) {
                Path candidate = current.resolve(component);
                if (!Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                    Files.createDirectory(candidate);
                }
                current = candidate.toRealPath();
                if (!current.startsWith(root) || !Files.isDirectory(current)) {
                    throw new IllegalArgumentException("父目录超出工作目录或不是目录");
                }
            }
        }
        Path result = current.resolve(filename);
        if (Files.exists(result, LinkOption.NOFOLLOW_LINKS)) {
            result = result.toRealPath();
            if (!result.startsWith(root) || !Files.isRegularFile(result)) {
                throw new IllegalArgumentException("目标超出工作目录或不是普通文件");
            }
        }
        return result;
    }
}
