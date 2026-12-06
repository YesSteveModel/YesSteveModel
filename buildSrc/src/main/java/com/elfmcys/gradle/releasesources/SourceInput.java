package com.elfmcys.gradle.releasesources;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.zip.ZipFile;
import javax.tools.SimpleJavaFileObject;

final class SourceInput extends SimpleJavaFileObject {
    private final String name;
    private final String fileName;
    private final String text;

    private SourceInput(URI uri, String name, String fileName, String text) {
        super(uri, Kind.SOURCE);
        this.name = name;
        this.fileName = fileName;
        this.text = text;
    }

    static List<SourceInput> files(Collection<File> files) throws IOException {
        List<SourceInput> sources = new ArrayList<>();
        Set<Path> seen = new HashSet<>();
        for (var file : files.stream().sorted().toList()) {
            Path path = file.toPath();
            if (seen.add(path.toRealPath())) {
                sources.add(new SourceInput(path.toUri(), path.toString(), file.getName(),
                    Files.readString(path, StandardCharsets.UTF_8)));
            }
        }
        return sources;
    }

    static List<SourceInput> archive(Path path) throws IOException {
        List<SourceInput> sources = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try (var zip = new ZipFile(path.toFile())) {
            for (var entry : zip.stream().filter(item -> !item.isDirectory() && item.getName().endsWith(".java"))
                .toList()) {
                String name = entry.getName();
                if (!seen.add(name)) {
                    throw new IOException("Duplicate Java source: " + path + "!/" + name);
                }
                try (var stream = zip.getInputStream(entry)) {
                    URI uri = new URI("archive-source", null, path.toUri().getPath() + "!/" + name, null);
                    sources.add(new SourceInput(uri, path + "!/" + name, name.substring(name.lastIndexOf('/') + 1),
                        StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(stream.readAllBytes()))
                            .toString()));
                } catch (URISyntaxException e) {
                    throw new IOException("Invalid Java source path: " + path + "!/" + name, e);
                }
            }
        }
        return sources;
    }

    SourceInput withPublishedText(String relativePath, String rewritten) {
        try {
            return new SourceInput(new URI("published-source", null, "/" + relativePath, null), name, fileName,
                rewritten);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid published source path " + relativePath, e);
        }
    }

    String location(int position) {
        int line = 1;
        int lineStart = 0;
        for (int index = 0; index < position; index++) {
            char c = text.charAt(index);
            if (c == '\r' || c == '\n' && (index == 0 || text.charAt(index - 1) != '\r')) {
                line++;
            }
            if (c == '\r' || c == '\n') {
                lineStart = index + 1;
            }
        }
        return name + ":" + line + ":" + (position - lineStart + 1);
    }

    String fileName() {
        return fileName;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public String getCharContent(boolean ignoreEncodingErrors) {
        return text;
    }
}
