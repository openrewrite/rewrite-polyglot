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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.jgit.api.Git;
import org.openrewrite.jgit.transport.URIish;
import org.openrewrite.text.PlainTextParser;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static java.nio.file.Files.writeString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.PathUtils.separatorsToSystem;
import static org.openrewrite.jgit.util.FileUtils.*;

class OmniParserTest {

    @Test
    void isExcluded(@TempDir Path root) {
        OmniParser parser = OmniParser.builder(OmniParser.defaultResourceParsers())
          .exclusions(List.of(Path.of("pom.xml")))
          .build();
        assertThat(parser.isExcluded(root.resolve("pom.xml"), root)).isTrue();
    }

    @TempDir
    Path repo;

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void acceptedPaths(boolean gitRepo) throws Exception {
        touch(repo.resolve("file.xml"));
        mkdirs(repo.resolve("folder").toFile());
        touch(repo.resolve("folder/fileinfolder.xml"));
        touch(repo.resolve("newfile.xml"));

        touch(repo.resolve("pom.xml"));
        createSymLink(repo.resolve("symlink.xml").toFile(), "./newfile.xml");

        mkdirs(repo.resolve("build").toFile());
        touch(repo.resolve("ignored_directory_file.xml"));

        if (gitRepo) {
            initGit(repo);

            touch(repo.resolve("gitignored.xml"));
            touch(repo.resolve("localexclude.xml"));
            writeString(repo.resolve(".gitignore"), "gitignored.xml");
            mkdirs(repo.resolve(".git/info").toFile());
            writeString(repo.resolve(".git/info/exclude"), "localexclude.xml");
        }

        // Created after the initial commit, so that it stays untracked
        mkdirs(repo.resolve(".gradle").toFile());
        touch(repo.resolve(".gradle/foo.yml"));

        OmniParser parser = OmniParser.builder(OmniParser.defaultResourceParsers())
          .exclusions(List.of(Path.of("pom.xml")))
          .build();

        List<Path> paths = parser.acceptedPaths(repo);
        assertThat(paths).extracting(p -> repo.relativize(p).toString()).contains(
          "file.xml",
          "newfile.xml",
          separatorsToSystem("folder/fileinfolder.xml")
        ).doesNotContain(
          "pom.xml",
          "symlink.xml",
          separatorsToSystem("build/ignored_directory_file.xml"),
          "gitignored.xml",
          "localexclude.xml",
          separatorsToSystem(".gradle/foo.yml")
        );

        assertThat(parser.acceptedPaths(repo, repo.resolve("folder")))
          .containsExactlyInAnyOrder(repo.resolve("folder/fileinfolder.xml"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void acceptedPathsWithUnnormalizedSearchDir(boolean gitRepo) throws Exception {
        touch(repo.resolve("file.xml"));
        mkdirs(repo.resolve("folder/subfolder").toFile());
        touch(repo.resolve("folder/fileinfolder.xml"));

        if (gitRepo) {
            initGit(repo);
        }

        OmniParser parser = OmniParser.builder(OmniParser.defaultResourceParsers()).build();

        List<Path> rootPaths = normalized(parser.acceptedPaths(repo));

        // All resolve back to root — should return same files as acceptedPaths(repo, repo)
        assertThat(normalized(parser.acceptedPaths(repo, repo.resolve("folder/.."))))
          .containsExactlyInAnyOrderElementsOf(rootPaths);
        assertThat(normalized(parser.acceptedPaths(repo, repo.resolve("."))))
          .containsExactlyInAnyOrderElementsOf(rootPaths);
        assertThat(normalized(parser.acceptedPaths(repo, repo.resolve("folder/subfolder/../.."))))
          .containsExactlyInAnyOrderElementsOf(rootPaths);

        // Resolves to "folder" — should return same as explicit folder search
        List<Path> folderPaths = normalized(parser.acceptedPaths(repo, repo.resolve("folder")));
        assertThat(normalized(parser.acceptedPaths(repo, repo.resolve("folder/../folder"))))
          .containsExactlyInAnyOrderElementsOf(folderPaths);
    }

    @Test
    void acceptedPathsUnderSymlinkedRootWithoutGitRepository(@TempDir Path links) throws Exception {
        // "build" is an ignored directory name, so directories must be judged by their path under the link.
        Path real = Files.createDirectories(links.resolve("build/repo"));
        touch(real.resolve("file.xml"));
        Path link = links.resolve("repo");
        createSymLink(link.toFile(), real.toString());

        assertThat(OmniParser.builder(OmniParser.defaultResourceParsers()).build().acceptedPaths(link))
          .containsExactly(link.resolve("file.xml"));
    }

    @Test
    void symlinkedSearchDirBelowRootIsNotFollowed(@TempDir Path shared) throws Exception {
        touch(shared.resolve("file.xml"));
        createSymLink(repo.resolve("vendor").toFile(), shared.toString());

        assertThat(OmniParser.builder(OmniParser.defaultResourceParsers()).build()
          .acceptedPaths(repo, repo.resolve("vendor")))
          .isEmpty();
    }

    private static List<Path> normalized(List<Path> paths) {
        return paths.stream().map(Path::normalize).toList();
    }

    /**
     * For some parsers it is acceptable to parse sources independently, e.g.: xml.
     * This isn't the case for Java and similar languages where related sources need to be parsed together
     * so that references to types defined in other sources can be understood and type-attributed.
     */
    @Test
    void javaSourcesNotSensitiveToOrder() throws Exception {
        Path superPath = repo.resolve("Super.java");
        Files.write(superPath, "public class Super {}".getBytes());
        Path basePath = repo.resolve("Base.java");
        Files.write(basePath, "public class Base extends Super {}".getBytes());
        Path otherPath = repo.resolve("text.txt");
        Files.write(otherPath, "text".getBytes());

        List<SourceFile> parsed = OmniParser.builder(JavaParser.fromJavaVersion().build())
          .build()
          .parse(List.of(basePath, superPath, otherPath), repo, new InMemoryExecutionContext())
          .toList();

        assertThat(parsed).hasSize(2);
        assertThat(parsed.stream()
          .filter(it -> it.getSourcePath().toString().contains("Base"))
          .map(J.CompilationUnit.class::cast)
          .findAny())
          .isPresent()
          .get()
          .as("Type attribution for class \"Base\" class should include that its supertype is \"Super\"")
          .matches(base -> {
              JavaType.FullyQualified baseType = base.getClasses().getFirst().getType();
              if (baseType instanceof JavaType.Class) {
                  return TypeUtils.isWellFormedType(baseType.getSupertype());
              }
              return false;
          });
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void buildRootDiffersFromRepositoryRoot(boolean gitRepo) throws Exception {
        if(gitRepo) {
            initGit(repo);
        }
        Path projectRoot = repo.resolve("project");
        mkdirs(projectRoot.resolve(".gradle").toFile());
        touch(projectRoot.resolve(".gradle/foo.yml"));
        touch(projectRoot.resolve("build.gradle"));
        List<Path> paths = OmniParser.builder(OmniParser.defaultResourceParsers())
          .build()
          .acceptedPaths(repo, projectRoot).stream()
          .map(repo::relativize)
          .toList();

        assertThat(paths)
          .contains(Path.of("project/build.gradle"))
          .doesNotContain(Path.of("project/.gradle/foo.yml"));
    }

    @Test
    void trackedFilesMatchingGitIgnoreAreNotIgnored() throws Exception {
        initGit(repo);

        // Create and commit files first
        Path trackedFile = repo.resolve("tracked.xml");
        touch(trackedFile);
        Path trackedInDir = repo.resolve("config/settings.xml");
        mkdirs(trackedInDir.getParent().toFile());
        touch(trackedInDir);

        try (Git git = Git.open(repo.toFile())) {
            git.add().addFilepattern("tracked.xml").addFilepattern("config/settings.xml").call();
            git.commit().setSign(false).setMessage("add tracked files").call();

            // Now add them to .gitignore (but don't git rm them — they remain tracked)
            writeString(repo.resolve(".gitignore"), "tracked.xml\nconfig/\n");
            git.add().addFilepattern(".gitignore").call();
            git.commit().setSign(false).setMessage("add gitignore").call();
        }

        OmniParser parser = OmniParser.builder(OmniParser.defaultResourceParsers()).build();
        List<Path> paths = parser.acceptedPaths(repo);
        assertThat(paths).extracting(p -> repo.relativize(p).toString()).contains(
                "tracked.xml",
                separatorsToSystem("config/settings.xml")
        );
    }

    @Test
    void untrackedFilesMatchingGitIgnoreAreIgnored() throws Exception {
        initGit(repo);

        // Add .gitignore first
        writeString(repo.resolve(".gitignore"), "untracked.xml\ntemp/\n");
        try (Git git = Git.open(repo.toFile())) {
            git.add().addFilepattern(".gitignore").call();
            git.commit().setSign(false).setMessage("add gitignore").call();
        }

        // Create files that are never committed — they should be ignored
        touch(repo.resolve("untracked.xml"));
        mkdirs(repo.resolve("temp").toFile());
        touch(repo.resolve("temp/data.xml"));

        OmniParser parser = OmniParser.builder(OmniParser.defaultResourceParsers()).build();
        List<Path> paths = parser.acceptedPaths(repo);
        assertThat(paths).extracting(p -> repo.relativize(p).toString()).doesNotContain(
                "untracked.xml",
                separatorsToSystem("temp/data.xml")
        );
    }

    @Test
    void trackedFilesUnderDefaultIgnoredDirectoryNamesAreAccepted() throws Exception {
        initGit(repo);
        touchWithParents(repo.resolve(".github/build/release.yml"));
        touchWithParents(repo.resolve("docs/build/index.html"));
        try (Git git = Git.open(repo.toFile())) {
            git.add().addFilepattern(".github").addFilepattern("docs").call();
            git.commit().setSign(false).setMessage("add tracked build directories").call();
        }

        assertThat(OmniParser.builder(OmniParser.defaultResourceParsers(), new PlainTextParser()).build().acceptedPaths(repo))
          .extracting(p -> repo.relativize(p).toString())
          .contains(
            separatorsToSystem(".github/build/release.yml"),
            separatorsToSystem("docs/build/index.html")
          );
    }

    @Test
    void untrackedDefaultIgnoredDirectoryWithoutGitIgnoreIsNotAccepted() throws Exception {
        initGit(repo);
        touchWithParents(repo.resolve("build/out.json"));

        assertThat(OmniParser.builder(OmniParser.defaultResourceParsers()).build().acceptedPaths(repo))
          .extracting(p -> repo.relativize(p).toString())
          .doesNotContain(separatorsToSystem("build/out.json"));
    }

    @Test
    void untrackedGitIgnoredDefaultIgnoredDirectoryIsNotAccepted() throws Exception {
        initGit(repo);
        writeString(repo.resolve(".gitignore"), "build/\n");
        try (Git git = Git.open(repo.toFile())) {
            git.add().addFilepattern(".gitignore").call();
            git.commit().setSign(false).setMessage("add gitignore").call();
        }
        touchWithParents(repo.resolve("build/out.json"));

        assertThat(OmniParser.builder(OmniParser.defaultResourceParsers()).build().acceptedPaths(repo))
          .extracting(p -> repo.relativize(p).toString())
          .doesNotContain(separatorsToSystem("build/out.json"));
    }

    @Test
    void trackedNodeModulesIsNotAccepted() throws Exception {
        initGit(repo);
        touchWithParents(repo.resolve("node_modules/lib/package.json"));
        touchWithParents(repo.resolve("web/node_modules/lib/index.js"));
        try (Git git = Git.open(repo.toFile())) {
            git.add().addFilepattern("node_modules").addFilepattern("web").call();
            git.commit().setSign(false).setMessage("vendor dependencies").call();
        }

        assertThat(OmniParser.builder(OmniParser.defaultResourceParsers(), new PlainTextParser()).build().acceptedPaths(repo))
          .extracting(p -> repo.relativize(p).toString())
          .doesNotContain(
            separatorsToSystem("node_modules/lib/package.json"),
            separatorsToSystem("web/node_modules/lib/index.js")
          );
    }

    private static void touchWithParents(Path file) throws Exception {
        mkdirs(file.getParent().toFile(), true);
        touch(file);
    }

    void initGit(Path repositoryPath) {
        try (Git git = Git.init().setDirectory(repositoryPath.toFile()).call()) {
            git.remoteSetUrl().setRemoteName("origin").setRemoteUri(
                new URIish().setHost("git@github.com").setPort(80)
                  .setPath("acme/" + repositoryPath.getFileName() + ".git"))
              .call();
            git.add().addFilepattern(".").call();
            git.commit().setSign(false).setMessage("init commit").call();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
