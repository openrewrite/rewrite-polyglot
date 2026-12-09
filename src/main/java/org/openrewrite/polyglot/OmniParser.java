/*
 * Copyright 2025 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.polyglot;

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.docker.DockerParser;
import org.openrewrite.gradle.GradleParser;
import org.openrewrite.groovy.GroovyParser;
import org.openrewrite.hcl.HclParser;
import org.openrewrite.java.internal.JavaTypeFactory;
import org.openrewrite.jgit.api.Git;
import org.openrewrite.jgit.dircache.DirCacheIterator;
import org.openrewrite.jgit.lib.FileMode;
import org.openrewrite.jgit.lib.Repository;
import org.openrewrite.jgit.treewalk.FileTreeIterator;
import org.openrewrite.jgit.treewalk.TreeWalk;
import org.openrewrite.jgit.treewalk.filter.PathFilter;
import org.openrewrite.json.JsonParser;
import org.openrewrite.properties.PropertiesParser;
import org.openrewrite.protobuf.ProtoParser;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.xml.XmlParser;
import org.openrewrite.yaml.YamlParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.stream.Collectors.groupingBy;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.PathUtils.separatorsToUnix;

@SuppressWarnings("unused")
@RequiredArgsConstructor(access = AccessLevel.PRIVATE)
public class OmniParser implements Parser {

    private static final Parser NOOP_PARSER = new Parser() {
        @Override
        public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo, ExecutionContext ctx) {
            return Stream.empty();
        }

        @Override
        public boolean accept(Path path) {
            return true;
        }

        @Override
        public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
            return prefix;
        }
    };

    private static final Collection<String> DEFAULT_IGNORED_DIRECTORIES = new HashSet<>(asList(
            "build",
            "target",
            "out",
            ".gradle",
            ".idea",
            ".project",
            "node_modules",
            ".git",
            ".metadata",
            ".DS_Store"
    ));

    private final Collection<Path> exclusions;
    private final Collection<PathMatcher> exclusionMatchers;
    private final int sizeThresholdMb;
    private final boolean parallel;
    private final List<Parser> parsers;
    private final Consumer<Integer> onParse;

    /**
     * Does not include text and quark parsers. We leave it up to the caller to determine
     * what the division of labor should be between PlainText and the Quark parsers, if any.
     */
    public static List<Parser> defaultResourceParsers() {
        return defaultResourceParsers(null);
    }

    /**
     * Like {@link #defaultResourceParsers()} but routes {@link GroovyParser} and
     * {@link GradleParser} through the supplied {@code typeFactory}. Callers that
     * also feed type-producing parsers (Java, Kotlin, ...) into the same OmniParser
     * must pass the shared factory here, otherwise the resource-side Groovy/Gradle
     * parsers mint a parallel JavaType graph that collides with the typed parsers'
     * graph when both write into the same downstream type table.
     */
    public static List<Parser> defaultResourceParsers(@Nullable JavaTypeFactory typeFactory) {
        // do not assign to static field, or class initialization on OmniParser will
        // cause these parsers to get built, potentially triggering undesirable side effects
        GroovyParser.Builder groovy = GroovyParser.builder();
        GradleParser.Builder gradle = GradleParser.builder();
        if (typeFactory != null) {
            groovy.typeFactory(typeFactory);
            gradle.typeFactory(typeFactory);
        }
        return new ArrayList<>(asList(
                new JsonParser(),
                new XmlParser(),
                new YamlParser(),
                new PropertiesParser(),
                new ProtoParser(),
                new TomlParser(),
                new DockerParser(),
                HclParser.builder().build(),
                groovy.build(),
                gradle.build()
        ));
    }

    public Stream<SourceFile> parseAll(Path rootDir) {
        return parse(acceptedPaths(rootDir), rootDir, new InMemoryExecutionContext());
    }

    @Override
    public Stream<SourceFile> parse(Iterable<Path> sourceFiles, @Nullable Path relativeTo, ExecutionContext ctx) {
        int count = 0;
        for (Path ignored : sourceFiles) {
            count++;
        }
        onParse.accept(count);
        return Parser.super.parse(sourceFiles, relativeTo, ctx);
    }

    public List<Path> acceptedPaths(Path rootDir) {
        return acceptedPaths(rootDir, rootDir);
    }

    public List<Path> acceptedPaths(Path rootDir, Path searchDir) {
        Path normalizedSearchDir = searchDir.normalize();
        if (!Files.exists(normalizedSearchDir)) {
            return emptyList();
        }

        List<Path> accepted = new ArrayList<>();
        Repository repository = getRepository(rootDir);
        if (repository != null) {
            try (TreeWalk walk = new TreeWalk(repository)) {
                FileTreeIterator fileTreeIterator = new FileTreeIterator(repository);
                walk.addTree(fileTreeIterator);
                walk.addTree(new DirCacheIterator(repository.readDirCache()));
                // Link the FileTreeIterator to the DirCacheIterator so that
                // FileTreeIterator.createSubtreeIterator() can check the index
                // before skipping ignored directories containing tracked files.
                fileTreeIterator.setDirCacheIterator(walk, 1);
                // Confine the tree walk to searchDir; skip the filter when searchDir is rootDir
                if (!rootDir.equals(normalizedSearchDir)) {
                    String relativePath = separatorsToUnix(rootDir.relativize(normalizedSearchDir).toString());
                    walk.setFilter(PathFilter.create(relativePath));
                }
                while (walk.next()) {
                    FileTreeIterator workingTreeIterator = walk.getTree(0, FileTreeIterator.class);
                    if (workingTreeIterator == null) {
                        continue;
                    }
                    DirCacheIterator dirCacheIterator = walk.getTree(1, DirCacheIterator.class);
                    String pathString = workingTreeIterator.getEntryPathString();
                    Path path = rootDir.resolve(pathString);
                    FileMode mode = workingTreeIterator.getEntryFileMode();
                    // Only treat as ignored if it matches gitignore AND is not tracked in the index
                    boolean isIgnored = workingTreeIterator.isEntryIgnored() && dirCacheIterator == null;
                    String name = path.getFileName().toString();
                    if (mode.equals(FileMode.TREE) &&
                            !isExcluded(path, rootDir) &&
                            (!DEFAULT_IGNORED_DIRECTORIES.contains(name) ||
                                    // A tracked directory holds source, whatever its name. A tracked
                                    // node_modules is vendored dependencies, kept out of the LST.
                                    dirCacheIterator != null && !".git".equals(name) && !"node_modules".equals(name)) &&
                            !isIgnored) {
                        walk.enterSubtree();
                    } else if ((mode.equals(FileMode.EXECUTABLE_FILE) || mode.equals(FileMode.REGULAR_FILE)) &&
                            !isIgnored &&
                            !isExcluded(path, rootDir) &&
                            // Use getEntryLength() (stat-based) instead of getEntryContentLength()
                            // which reads the entire file through jgit's filter pipeline.
                            isWithinSizeThreshold(workingTreeIterator.getEntryLength())) {
                        for (Parser parser : parsers) {
                            if (parser.accept(path)) {
                                accepted.add(path);
                                break;
                            }
                        }
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        } else {
            try {
                // Files.walkFileTree treats a start path that is a symbolic link as a file. A symlinked
                // root is walked at its real path and each visited path is reported under the root as
                // given. A symlinked searchDir below the root is not followed, like any nested symlink.
                boolean followRoot = normalizedSearchDir.equals(rootDir.normalize()) &&
                                     Files.isSymbolicLink(normalizedSearchDir);
                Path start = followRoot ? normalizedSearchDir.toRealPath() : normalizedSearchDir;
                Files.walkFileTree(start, new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path visited, BasicFileAttributes attrs) {
                        Path dir = underSearchDir(visited);
                        return isExcluded(dir, rootDir) ||
                                isIgnoredDirectory(dir, normalizedSearchDir) ?
                                FileVisitResult.SKIP_SUBTREE :
                                FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path visited, BasicFileAttributes attrs) {
                        Path file = underSearchDir(visited);
                        if (!attrs.isOther() && !attrs.isSymbolicLink() &&
                                !isExcluded(file, rootDir) &&
                                isWithinSizeThreshold(attrs.size())
                        ) {
                            for (Parser parser : parsers) {
                                if (parser.accept(file)) {
                                    accepted.add(file);
                                    break;
                                }
                            }
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    private Path underSearchDir(Path visited) {
                        return followRoot ? normalizedSearchDir.resolve(start.relativize(visited)) : visited;
                    }
                });
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        return accepted;
    }

    private @Nullable Repository getRepository(Path rootDir) {
        try (Git git = Git.open(rootDir.toFile())) {
            return git.getRepository();
        } catch (IOException e) {
            // no git
            return null;
        }
    }

    @Override
    public Stream<SourceFile> parseInputs(Iterable<Input> sources, @Nullable Path relativeTo,
                                          ExecutionContext ctx) {
        // Group inputs by parser so that source files which need to be parsed together are.
        // e.g.: Two java classes which reference each other must be passed into JavaParser together
        Map<Parser, List<Input>> parserToInputs = StreamSupport.stream(sources.spliterator(), false)
                .collect(groupingBy(input -> {
                    Path path = input.getPath();
                    for (Parser parser : parsers) {
                        if (parser.accept(path)) {
                            return parser;
                        }
                    }
                    return NOOP_PARSER;
                }));

        Stream<SourceFile> result = Stream.empty();
        for (Map.Entry<Parser, List<Input>> entry : parserToInputs.entrySet()) {
            Parser parser = entry.getKey();
            List<Input> inputs = entry.getValue();
            result = Stream.concat(result, parser.parseInputs(inputs, relativeTo, ctx));
        }
        return result;
    }

    @Override
    public boolean accept(Path path) {
        for (Parser parser : parsers) {
            if (parser.accept(path)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Path sourcePathFromSourceText(Path prefix, String sourceCode) {
        return Paths.get("resource.me");
    }

    private boolean isWithinSizeThreshold(long fileSize) {
        return sizeThresholdMb <= 0 || fileSize <= sizeThresholdMb * 1024L * 1024L;
    }

    boolean isExcluded(Path path, Path rootDir) {
        Path relativePath;
        if (path.isAbsolute()) {
            relativePath = rootDir.relativize(path);
        } else {
            relativePath = path;
        }
        if (exclusions.contains(path) || exclusions.contains(relativePath)) {
            return true;
        }
        for (PathMatcher excluded : exclusionMatchers) {
            if (excluded.matches(relativePath)) {
                return true;
            }
        }
        return false;
    }

    private boolean isIgnoredDirectory(Path path, Path rootDir) {
        for (Path pathSegment : rootDir.relativize(path)) {
            if (DEFAULT_IGNORED_DIRECTORIES.contains(pathSegment.toString())) {
                return true;
            }
        }
        return false;
    }

    public static Builder builder(Parser... parsers) {
        return builder(asList(parsers));
    }

    public static Builder builder(List<Parser> parsers, Parser... more) {
        if (more.length > 0) {
            List<Parser> all = new ArrayList<>(parsers);
            all.addAll(asList(more));
            parsers = all;
        }
        return new Builder(parsers);
    }

    public static class Builder extends Parser.Builder {
        private Collection<Path> exclusions = emptyList();
        private Collection<PathMatcher> exclusionMatchers = emptyList();
        private int sizeThresholdMb = 10;
        private boolean parallel;
        private Consumer<Integer> onParse = inputCount -> {
        };
        private final List<Parser> parsers;

        public Builder(List<Parser> parsers) {
            super(SourceFile.class);
            this.parsers = parsers;
        }

        public Builder exclusions(Collection<Path> exclusions) {
            this.exclusions = new LinkedHashSet<>(exclusions);
            return this;
        }

        public Builder exclusionMatchers(Collection<PathMatcher> exclusions) {
            this.exclusionMatchers = exclusions;
            return this;
        }

        public Builder exclusionMatchers(Path basePath, Iterable<String> exclusions) {
            return exclusionMatchers(StreamSupport.stream(exclusions.spliterator(), false)
                    .map(o -> basePath.getFileSystem().getPathMatcher("glob:" + o))
                    .collect(toList()));
        }

        public Builder sizeThresholdMb(int sizeThresholdMb) {
            this.sizeThresholdMb = sizeThresholdMb;
            return this;
        }

        public Builder onParse(Consumer<Integer> onParse) {
            this.onParse = onParse;
            return this;
        }

        /**
         * Resource parsers are safe to execute in parallel. This is not true of all parsers, for example
         * the MavenParser.
         *
         * @param parallel whether the parser stream should be parallelized.
         * @return this builder.
         */
        public Builder parallel(boolean parallel) {
            this.parallel = parallel;
            return this;
        }

        @Override
        public OmniParser build() {
            return new OmniParser(exclusions, exclusionMatchers, sizeThresholdMb, parallel, parsers, onParse);
        }

        @Override
        public String getDslName() {
            return "omni";
        }
    }
}
