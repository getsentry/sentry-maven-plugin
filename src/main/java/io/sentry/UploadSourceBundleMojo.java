package io.sentry;

import static io.sentry.config.PluginConfig.*;

import io.sentry.cli.SentryCliRunner;
import io.sentry.telemetry.SentryTelemetryService;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.inject.Inject;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.model.Resource;
import org.apache.maven.plugin.AbstractMojo;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.plugins.annotations.LifecyclePhase;
import org.apache.maven.plugins.annotations.Mojo;
import org.apache.maven.plugins.annotations.Parameter;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.RepositorySystem;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mojo(name = "uploadSourceBundle", defaultPhase = LifecyclePhase.GENERATE_RESOURCES)
public class UploadSourceBundleMojo extends AbstractMojo {

  private static Logger logger = LoggerFactory.getLogger(UploadSourceBundleMojo.class);

  @Parameter(property = "sentry.cli.debug", defaultValue = DEFAULT_DEBUG_SENTRY_CLI_STRING)
  private boolean debugSentryCli;

  @Parameter(property = "sentry.cli.path")
  private @Nullable String sentryCliExecutablePath;

  @Parameter(property = "sentry.org")
  private @Nullable String org;

  @Parameter(property = "sentry.project")
  private @Nullable String project;

  @Parameter(property = "sentry.url")
  private @Nullable String url;

  @Parameter(property = "sentry.authToken")
  private @Nullable String authToken;

  @SuppressWarnings("NullAway")
  @Parameter(property = "project.build.directory")
  private @NotNull File outputDirectory;

  @SuppressWarnings("NullAway")
  @Parameter(defaultValue = "${project}", readonly = true)
  private @NotNull MavenProject mavenProject;

  @SuppressWarnings("NullAway")
  @Parameter(defaultValue = "${session}", readonly = true)
  private @NotNull MavenSession mavenSession;

  @Inject private @NotNull RepositorySystem repositorySystem;

  @Parameter(property = "additionalSourceDirsForSourceContext")
  private final @NotNull List<String> additionalSourceDirsForSourceContext = new ArrayList<>();

  @Parameter(defaultValue = DEFAULT_SKIP_STRING)
  private boolean skip;

  @Parameter(defaultValue = DEFAULT_SKIP_SOURCE_BUNDLE_STRING)
  private boolean skipSourceBundle;

  @Parameter(defaultValue = DEFAULT_IGNORE_SOURCE_BUNDLE_UPLOAD_FAILURE_STRING)
  private boolean ignoreSourceBundleUploadFailure;

  @Parameter(defaultValue = DEFAULT_REPRODUCIBLE_BUNDLE_ID_STRING)
  private boolean reproducibleBundleId;

  @Parameter(defaultValue = DEFAULT_SKIP_TELEMETRY_STRING)
  private boolean skipTelemetry;

  @Override
  public void execute() throws MojoExecutionException {
    final @Nullable String sentrySkipSourceUpload = System.getenv("SENTRY_SKIP_SOURCE_UPLOAD");
    if (skip || skipSourceBundle || "true".equalsIgnoreCase(sentrySkipSourceUpload)) {
      logger.info("Upload Source Bundle skipped");
      return;
    }

    final @NotNull String cliPath;
    try {
      cliPath =
          SentryCliProvider.getCliPath(mavenProject, sentryCliExecutablePath, repositorySystem);
    } catch (IOException e) {
      if (ignoreSourceBundleUploadFailure) {
        logger.warn("Failed to resolve the Sentry CLI, skipping the source bundle", e);
        return;
      }
      throw new MojoExecutionException(
          "Failed to resolve the Sentry CLI. Set <sentryCliExecutablePath> to a Sentry CLI v4"
              + " binary to use it instead.",
          e);
    }

    final @NotNull File collectedSourcesTargetDir = new File(sentryBuildDir(), "collected-sources");
    final @NotNull File sourceBundleTargetDir = new File(sentryBuildDir(), "source-bundle");
    final @NotNull SentryCliRunner cliRunner =
        new SentryCliRunner(
            debugSentryCli, cliPath, org, project, url, authToken, mavenProject, skipTelemetry);

    collectSources(collectedSourcesTargetDir);

    final @NotNull String bundleId =
        reproducibleBundleId
            ? generateDeterministicBundleId(collectedSourcesTargetDir)
            : UUID.randomUUID().toString();

    createDebugMetaPropertiesFile(bundleId);
    bundleSources(cliRunner, bundleId, collectedSourcesTargetDir, sourceBundleTargetDir);
    uploadSourceBundle(cliRunner, bundleId, sourceBundleTargetDir);
  }

  private void collectSources(final @NotNull File outputDir) throws MojoExecutionException {
    final @Nullable ISpan span = SentryTelemetryService.getInstance().startTask("collectSources");
    logger.debug("Collecting files from source directories");

    try {
      try {
        resetCollectedSourcesDirectory(outputDir);
      } catch (Throwable t) {
        handleSourceCollectionFailure(
            "Failed to reset collected sources directory " + outputDir, t);
      }

      final @Nullable List<String> sourceRootsPaths = mavenProject.getCompileSourceRoots();
      final @NotNull List<String> sourceDirsPaths =
          sourceRootsPaths == null ? new ArrayList<>() : new ArrayList<>(sourceRootsPaths);
      sourceDirsPaths.removeIf(Objects::isNull);
      sourceDirsPaths.addAll(additionalSourceDirsForSourceContext);

      if (sourceDirsPaths.isEmpty()) {
        logger.info("No source directories to collect and bundle");
      } else {
        logger.debug(
            "Copying files from the following directories to {} for inclusion in source bundle: {}",
            outputDir,
            String.join(",", sourceDirsPaths));
      }
      int count = 0;
      for (final @NotNull String sourceDirPath : sourceDirsPaths) {
        try {
          final @NotNull File sourceDir = new File(sourceDirPath);
          final @NotNull Path sourceDirAbsolutePath =
              sourceDir.toPath().toAbsolutePath().normalize();

          if (!sourceDir.exists()) {
            logger.error(
                "Not collecting sources in {}: directory does not exist", sourceDirAbsolutePath);
            continue;
          }
          if (!sourceDir.isDirectory()) {
            logger.error("Not collecting sources in {}: not a directory", sourceDirAbsolutePath);
            continue;
          }
          final @Nullable Path link = findLinkInSourceDirPath(sourceDirAbsolutePath);
          if (link != null) {
            logger.warn(
                "Not collecting sources in {}: {} is a link, links are not followed",
                sourceDirAbsolutePath,
                link);
            continue;
          }
          logger.debug("Collecting sources in {}", sourceDirPath);

          for (final @NotNull Path sourcePath : findRegularFiles(sourceDirAbsolutePath)) {
            final @NotNull Path relativePath = sourceDirAbsolutePath.relativize(sourcePath);
            final @NotNull Path destinationPath = outputDir.toPath().resolve(relativePath);
            try {
              Files.createDirectories(destinationPath.getParent());
              Files.copy(sourcePath, destinationPath, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
              handleSourceCollectionFailure(
                  "Failed to copy file from " + sourcePath + " to " + destinationPath, e);
            }
          }
          count++;
        } catch (MojoExecutionException e) {
          throw e;
        } catch (Throwable t) {
          handleSourceCollectionFailure("Failed to collect sources in " + sourceDirPath, t);
        }
      }
      logger.info("Collected sources from {} source directories", count);
    } finally {
      SentryTelemetryService.getInstance().endTask(span);
    }
  }

  /**
   * Links are never followed, so that files outside the source tree cannot end up in the uploaded
   * bundle. Windows junctions are reported as "other" by NIO, but so are reparse points that are
   * not links, such as OneDrive Files On-Demand. An "other" entry is therefore only treated as a
   * link if it resolves to a different location than its own.
   */
  private static boolean isLink(
      final @NotNull Path path, final @NotNull BasicFileAttributes attributes) {
    if (attributes.isSymbolicLink()) {
      return true;
    }
    if (!attributes.isOther()) {
      return false;
    }
    final @Nullable Path parent = path.toAbsolutePath().getParent();
    final @Nullable Path fileName = path.getFileName();
    if (parent == null || fileName == null) {
      return true;
    }
    try {
      return !path.toRealPath().equals(parent.toRealPath().resolve(fileName));
    } catch (IOException e) {
      return true;
    }
  }

  /**
   * Returns the first link on the path from the project root to {@code sourceDir} (inclusive), or
   * null if there is none. Directories at or above the project root are trusted. A source directory
   * outside the project is only checked itself, as it can only be added by configuration.
   */
  private @Nullable Path findLinkInSourceDirPath(final @NotNull Path sourceDir) throws IOException {
    final @NotNull List<Path> pathsToCheck = new ArrayList<>();
    final @Nullable Path projectRoot = findProjectRootContaining(sourceDir);
    if (projectRoot == null) {
      pathsToCheck.add(sourceDir);
    } else if (!projectRoot.equals(sourceDir)) {
      @NotNull Path current = projectRoot;
      for (final @NotNull Path component : projectRoot.relativize(sourceDir)) {
        current = current.resolve(component);
        pathsToCheck.add(current);
      }
    }

    for (final @NotNull Path path : pathsToCheck) {
      if (isLink(
          path, Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS))) {
        return path;
      }
    }
    return null;
  }

  /** The reactor root if it contains {@code sourceDir}, otherwise the module root if it does. */
  private @Nullable Path findProjectRootContaining(final @NotNull Path sourceDir) {
    final @Nullable MavenProject topLevelProject = mavenSession.getTopLevelProject();
    final @NotNull List<File> projectRoots = new ArrayList<>();
    if (topLevelProject != null && topLevelProject.getBasedir() != null) {
      projectRoots.add(topLevelProject.getBasedir());
    }
    if (mavenProject.getBasedir() != null) {
      projectRoots.add(mavenProject.getBasedir());
    }

    for (final @NotNull File projectRoot : projectRoots) {
      final @NotNull Path projectRootPath = projectRoot.toPath().toAbsolutePath().normalize();
      if (sourceDir.startsWith(projectRootPath)) {
        return projectRootPath;
      }
    }
    return null;
  }

  private @NotNull List<Path> findRegularFiles(final @NotNull Path sourceDir) throws IOException {
    final @NotNull List<Path> regularFiles = new ArrayList<>();
    Files.walkFileTree(
        sourceDir,
        new SimpleFileVisitor<Path>() {
          @Override
          public @NotNull FileVisitResult preVisitDirectory(
              final @NotNull Path directory, final @NotNull BasicFileAttributes attributes) {
            if (isLink(directory, attributes)) {
              logSkippedLink(directory);
              return FileVisitResult.SKIP_SUBTREE;
            }
            return FileVisitResult.CONTINUE;
          }

          @Override
          public @NotNull FileVisitResult visitFile(
              final @NotNull Path file, final @NotNull BasicFileAttributes attributes) {
            if (isLink(file, attributes)) {
              logSkippedLink(file);
            } else if (attributes.isRegularFile()
                // Non-link reparse points such as cloud files are "other" to NIO, but files to
                // java.io. FIFOs, sockets and devices are neither, so they are never read.
                || (attributes.isOther() && file.toFile().isFile())) {
              regularFiles.add(file);
            }
            return FileVisitResult.CONTINUE;
          }
        });
    return regularFiles;
  }

  private static void logSkippedLink(final @NotNull Path path) {
    logger.info("Not collecting {}: links are not included in the source bundle", path);
  }

  private void resetCollectedSourcesDirectory(final @NotNull File outputDir) throws IOException {
    final @NotNull Path outputPath = outputDir.toPath();
    if (Files.exists(outputPath, LinkOption.NOFOLLOW_LINKS)) {
      Files.walkFileTree(
          outputPath,
          new SimpleFileVisitor<Path>() {
            @Override
            public @NotNull FileVisitResult visitFile(
                final @NotNull Path file, final @NotNull BasicFileAttributes attributes)
                throws IOException {
              Files.delete(file);
              return FileVisitResult.CONTINUE;
            }

            @Override
            public @NotNull FileVisitResult postVisitDirectory(
                final @NotNull Path directory, final @Nullable IOException exception)
                throws IOException {
              if (exception != null) {
                throw exception;
              }
              Files.delete(directory);
              return FileVisitResult.CONTINUE;
            }
          });
    }
    Files.createDirectories(outputPath);
  }

  private void handleSourceCollectionFailure(
      final @NotNull String message, final @NotNull Throwable throwable)
      throws MojoExecutionException {
    logger.error(message, throwable);
    SentryTelemetryService.getInstance().captureError(throwable, "collectSources: " + message);
    if (reproducibleBundleId) {
      throw new MojoExecutionException(
          "Failed to collect sources for deterministic bundle ID: " + message, throwable);
    }
  }

  private @NotNull File sentryBuildDir() {
    return new File(outputDirectory, "sentry");
  }

  /**
   * Generates a deterministic bundle ID based on the MD5 hash of all collected source files. This
   * ensures reproducible builds produce the same bundle ID when the source files are identical.
   *
   * @param collectedSourcesDir the directory containing the collected source files
   * @return a UUID v4 string derived from the hash of the source files
   */
  private @NotNull String generateDeterministicBundleId(final @NotNull File collectedSourcesDir)
      throws MojoExecutionException {
    final @Nullable ISpan span =
        SentryTelemetryService.getInstance().startTask("generateDeterministicBundleId");
    try {
      final @NotNull MessageDigest digest = MessageDigest.getInstance("MD5");

      if (collectedSourcesDir.exists() && collectedSourcesDir.isDirectory()) {
        try (final @NotNull Stream<Path> stream = Files.walk(collectedSourcesDir.toPath())) {
          final @NotNull List<Path> sortedFiles =
              stream
                  .filter(Files::isRegularFile)
                  .sorted(
                      Comparator.comparing(
                          p ->
                              collectedSourcesDir
                                  .toPath()
                                  .relativize(p)
                                  .toString()
                                  .replace('\\', '/')))
                  .collect(Collectors.toList());

          for (final @NotNull Path file : sortedFiles) {
            final @NotNull String relativePath =
                collectedSourcesDir.toPath().relativize(file).toString().replace('\\', '/');
            updateDigestWithLengthPrefix(digest, relativePath.getBytes(StandardCharsets.UTF_8));

            // Include the file content in the hash
            final byte[] fileBytes = Files.readAllBytes(file);
            updateDigestWithLengthPrefix(digest, fileBytes);
          }
        }
      }

      final byte[] hashBytes = digest.digest();
      return bytesToUuid(hashBytes);
    } catch (NoSuchAlgorithmException e) {
      throw new MojoExecutionException("MD5 algorithm not available", e);
    } catch (IOException e) {
      SentryTelemetryService.getInstance().captureError(e, "generateDeterministicBundleId");
      throw new MojoExecutionException("Failed to read source files for bundle ID generation", e);
    } catch (Throwable t) {
      SentryTelemetryService.getInstance().captureError(t, "generateDeterministicBundleId");
      throw new MojoExecutionException("Failed to generate deterministic bundle ID", t);
    } finally {
      SentryTelemetryService.getInstance().endTask(span);
    }
  }

  private void updateDigestWithLengthPrefix(
      final @NotNull MessageDigest digest, final byte[] data) {
    digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(data.length).array());
    digest.update(data);
  }

  /**
   * Converts 16 bytes into a UUID v4 string format (RFC 4122).
   *
   * @param hashBytes the hash bytes (exactly 16 bytes expected from MD5)
   * @return a UUID string in the format xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx
   */
  private @NotNull String bytesToUuid(final byte[] hashBytes) {
    // Set version 4 (bits 12-15 of time_hi_and_version to 0100)
    hashBytes[6] = (byte) ((hashBytes[6] & 0x0F) | 0x40);
    // Set variant to RFC 4122 (bits 6-7 of clock_seq_hi_and_reserved to 10)
    hashBytes[8] = (byte) ((hashBytes[8] & 0x3F) | 0x80);

    final @NotNull ByteBuffer buffer = ByteBuffer.wrap(hashBytes);
    return new UUID(buffer.getLong(), buffer.getLong()).toString();
  }

  private void bundleSources(
      final @NotNull SentryCliRunner cliRunner,
      final @NotNull String bundleId,
      final @NotNull File collectedSourcesDir,
      final @NotNull File sourceBundleTargetDir)
      throws MojoExecutionException {
    final @Nullable ISpan span = SentryTelemetryService.getInstance().startTask("bundleSources");
    try {
      if (!sourceBundleTargetDir.exists()) {
        sourceBundleTargetDir.mkdirs();
      }
      logger.debug(
          "Bundling collected sources located in {}", collectedSourcesDir.getAbsolutePath());

      final @NotNull List<String> bundleSourcesCommand = new ArrayList<>();

      if (debugSentryCli) {
        bundleSourcesCommand.add("--log-level=debug");
      }

      bundleSourcesCommand.add("debug-file");
      bundleSourcesCommand.add("bundle-jvm");
      bundleSourcesCommand.add("--output=" + sourceBundleTargetDir.getAbsolutePath());
      bundleSourcesCommand.add("--debug-id=" + bundleId);
      bundleSourcesCommand.add(collectedSourcesDir.getAbsolutePath());

      cliRunner.runSentryCli(bundleSourcesCommand, true);
    } catch (Throwable t) {
      SentryTelemetryService.getInstance().captureError(t, "bundleSources");
      throw t;
    } finally {
      SentryTelemetryService.getInstance().endTask(span);
    }
  }

  private void uploadSourceBundle(
      final @NotNull SentryCliRunner cliRunner,
      final @NotNull String bundleId,
      final @NotNull File sourceBundleTargetDir)
      throws MojoExecutionException {
    final @Nullable ISpan span =
        SentryTelemetryService.getInstance().startTask("uploadSourceBundle");
    try {
      final @NotNull List<String> command = new ArrayList<>();

      if (debugSentryCli) {
        command.add("--log-level=debug");
      }

      command.add("debug-file");
      command.add("upload");
      command.add("--type=jvm");
      // v4 waits for server-side processing on CI by default, v3 did not.
      command.add("--no-wait");
      // Fails the upload when the CLI skips the bundle instead of uploading nothing.
      command.add("--id=" + bundleId);
      command.add("--require-all");
      command.add(sourceBundleTargetDir.getAbsolutePath());

      cliRunner.runSentryCli(command, true);
    } catch (Throwable t) {
      SentryTelemetryService.getInstance().captureError(t, "uploadSourceBundle");
      if (ignoreSourceBundleUploadFailure) {
        logger.warn("Source bundle upload failed, ignored by configuration");
      } else {
        throw t;
      }
    } finally {
      SentryTelemetryService.getInstance().endTask(span);
    }
  }

  private void createDebugMetaPropertiesFile(final @NotNull String bundleId)
      throws MojoExecutionException {
    final @Nullable ISpan span =
        SentryTelemetryService.getInstance().startTask("createDebugMetaPropertiesFile");
    final @NotNull File sentryBuildDir = new File(sentryBuildDir(), "properties");
    if (!sentryBuildDir.exists()) {
      sentryBuildDir.mkdirs();
    }

    final @NotNull File debugMetaFile = new File(sentryBuildDir, "sentry-debug-meta.properties");

    try (final @NotNull BufferedWriter fileWriter =
            Files.newBufferedWriter(debugMetaFile.toPath(), StandardCharsets.UTF_8)) {
      // Write properties without timestamp comment for reproducible builds
      // Properties are written in sorted order for consistency
      fileWriter.write("# Generated by sentry-maven-plugin");
      fileWriter.write("\n");
      fileWriter.write("io.sentry.build-tool=maven");
      fileWriter.write("\n");
      fileWriter.write("io.sentry.bundle-ids=" + bundleId);
      fileWriter.write("\n");

      final @NotNull Resource resource = new Resource();
      resource.setDirectory(sentryBuildDir.getPath());
      resource.setFiltering(false);
      mavenProject.addResource(resource);
    } catch (IOException e) {
      SentryTelemetryService.getInstance().captureError(e, "createDebugMetaPropertiesFile");
      throw new MojoExecutionException("Error creating file " + debugMetaFile, e);
    } catch (Throwable t) {
      SentryTelemetryService.getInstance().captureError(t, "createDebugMetaPropertiesFile");
      throw t;
    } finally {
      SentryTelemetryService.getInstance().endTask(span);
    }
  }
}
