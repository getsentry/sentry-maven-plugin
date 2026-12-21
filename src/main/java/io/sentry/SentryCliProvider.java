package io.sentry;

import java.io.*;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Scanner;
import java.util.zip.GZIPInputStream;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuildingRequest;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds the Sentry CLI to run. Unless a path is configured, the CLI for the host is resolved as
 * {@code io.sentry:sentry-cli} from the plugin repositories, so mirrors, proxies and offline mode
 * in {@code settings.xml} apply. It is checked against the SHA-256 pinned in {@code
 * sentry-cli.properties} and unpacked next to the artifact in the local repository.
 */
public class SentryCliProvider {

  private static final @NotNull Logger logger = LoggerFactory.getLogger(SentryCliProvider.class);

  public static @NotNull String getCliPath(
      final @NotNull MavenProject mavenProject,
      final @Nullable String cliPathParameter,
      final @NotNull RepositorySystem repositorySystem)
      throws IOException {
    final @Nullable String configuredPath = getConfiguredCliPath(mavenProject, cliPathParameter);
    if (configuredPath != null) {
      return configuredPath;
    }

    final @Nullable String classifier = getClassifier();
    if (classifier == null) {
      logger.warn(
          "Sentry CLI v4 has no build for {} {}, running `sentry` from the PATH. Set"
              + " <sentryCliExecutablePath> to use another Sentry CLI v4 binary.",
          System.getProperty("os.name"),
          System.getProperty("os.arch"));
      return "sentry";
    }

    return resolveCli(mavenProject, repositorySystem, classifier).getAbsolutePath();
  }

  /**
   * Like {@link #getCliPath}, but never resolves the CLI: returns {@code null} unless a path is
   * configured or an earlier build already resolved the CLI into the local repository.
   */
  public static @Nullable String getCliPathIfAvailable(
      final @NotNull MavenProject mavenProject, final @Nullable String cliPathParameter) {
    final @Nullable String configuredPath = getConfiguredCliPath(mavenProject, cliPathParameter);
    if (configuredPath != null) {
      return configuredPath;
    }

    final @Nullable String classifier = getClassifier();
    if (classifier == null) {
      return null;
    }
    try {
      final @NotNull String version = loadCliProperties().getProperty("version");
      final @NotNull RepositorySystemSession session = repositorySession(mavenProject);
      final @NotNull File archive =
          new File(
              session.getLocalRepository().getBasedir(),
              session
                  .getLocalRepositoryManager()
                  .getPathForLocalArtifact(cliArtifact(version, classifier)));
      final @NotNull File cli = unpackedCli(archive, version, classifier);
      return cli.isFile() ? cli.getAbsolutePath() : null;
    } catch (IOException e) {
      logger.debug("Could not look for the Sentry CLI in the local repository", e);
      return null;
    }
  }

  private static @Nullable String getConfiguredCliPath(
      final @NotNull MavenProject mavenProject, final @Nullable String cliPathParameter) {
    if (cliPathParameter != null && !cliPathParameter.isEmpty()) {
      return cliPathParameter;
    }

    final @Nullable String pathFromProperties = searchCliInPropertiesFile(mavenProject);

    if (pathFromProperties != null && !pathFromProperties.isEmpty()) {
      logger.info("Cli found in sentry properties, using " + pathFromProperties);
      return pathFromProperties;
    }
    return null;
  }

  private static @Nullable String searchCliInPropertiesFile(
      final @NotNull MavenProject mavenProject) {
    @NotNull File propertiesFileToUse = new File(mavenProject.getBasedir(), "sentry.properties");

    if (!propertiesFileToUse.exists() && mavenProject.getParent() != null) {
      propertiesFileToUse = new File(mavenProject.getParent().getBasedir(), "sentry.properties");
    }

    try (final @NotNull FileInputStream inputStream = new FileInputStream(propertiesFileToUse)) {
      final @NotNull Properties sentryProperties = new Properties();
      sentryProperties.load(inputStream);

      return sentryProperties.getProperty("cli.executable");

    } catch (IOException e) {
      logger.info("Properties file not found");
      return null;
    }
  }

  /** The Maven classifier of the CLI for this host, such as {@code linux-x86_64}. */
  public static @Nullable String getClassifier() {
    final @NotNull String osName = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    final @NotNull String osArch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);

    final @NotNull String arch;
    if (osArch.equals("amd64") || osArch.equals("x86_64")) {
      arch = "x86_64";
    } else if (osArch.equals("aarch64") || osArch.equals("arm64")) {
      arch = "aarch_64";
    } else {
      return null;
    }

    if (osName.contains("mac")) {
      return "osx-" + arch;
    }
    if (osName.contains("linux")) {
      return "linux-" + arch + (isMusl(arch) ? "-musl" : "");
    }
    if (osName.contains("win")) {
      return "windows-" + arch;
    }
    return null;
  }

  /**
   * Same check as the CLI's own installer: {@code ldd --version} names the running libc. The musl
   * loader alone is not enough, since glibc hosts with the musl package installed have it too.
   */
  private static boolean isMusl(final @NotNull String arch) {
    try {
      final Process ldd = new ProcessBuilder("ldd", "--version").redirectErrorStream(true).start();
      final String output;
      try (final Scanner scanner = new Scanner(ldd.getInputStream(), "UTF-8").useDelimiter("\\A")) {
        output = scanner.hasNext() ? scanner.next() : "";
      }
      ldd.waitFor();
      return output.toLowerCase(Locale.ROOT).contains("musl");
    } catch (IOException e) {
      // No ldd, so fall back to looking for the musl loader.
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    final String loaderArch = "x86_64".equals(arch) ? "x86_64" : "aarch64";
    return new File("/lib/ld-musl-" + loaderArch + ".so.1").isFile();
  }

  private static synchronized @NotNull File resolveCli(
      final @NotNull MavenProject mavenProject,
      final @NotNull RepositorySystem repositorySystem,
      final @NotNull String classifier)
      throws IOException {
    final @NotNull Properties cliProperties = loadCliProperties();
    final @NotNull String version = cliProperties.getProperty("version");
    final @Nullable String expectedSha256 = cliProperties.getProperty(classifier);
    if (expectedSha256 == null) {
      throw new IOException("No pinned SHA-256 for the " + classifier + " Sentry CLI");
    }

    final @NotNull RepositorySystemSession session = repositorySession(mavenProject);
    final @NotNull List<RemoteRepository> repositories =
        repositorySystem.newResolutionRepositories(
            session, mavenProject.getRemotePluginRepositories());
    final @NotNull DefaultArtifact artifact = cliArtifact(version, classifier);
    final @NotNull File archive;
    try {
      archive =
          repositorySystem
              .resolveArtifact(session, new ArtifactRequest(artifact, repositories, null))
              .getArtifact()
              .getFile();
    } catch (ArtifactResolutionException e) {
      throw new IOException("Failed to resolve " + artifact, e);
    }

    final @NotNull File cli = unpackedCli(archive, version, classifier);
    if (cli.isFile()) {
      return cli;
    }

    final @NotNull Path tempFile =
        Files.createTempFile(archive.getParentFile().toPath(), cli.getName(), ".tmp");
    try {
      final @NotNull String actualSha256 = unzip(archive, tempFile);
      if (!actualSha256.equalsIgnoreCase(expectedSha256)) {
        throw new IOException(
            "SHA-256 of "
                + archive
                + " is "
                + actualSha256
                + ", expected "
                + expectedSha256
                + ". Not using it.");
      }
      if (!tempFile.toFile().setExecutable(true)) {
        throw new IOException("Failed to make " + tempFile + " executable");
      }
      try {
        Files.move(tempFile, cli.toPath(), StandardCopyOption.ATOMIC_MOVE);
      } catch (FileAlreadyExistsException e) {
        // Another build unpacked and verified the same file in the meantime.
      }
    } finally {
      Files.deleteIfExists(tempFile);
    }
    return cli;
  }

  private static @NotNull Properties loadCliProperties() throws IOException {
    final @NotNull Properties cliProperties = new Properties();
    try (final @Nullable InputStream inputStream =
            SentryCliProvider.class.getResourceAsStream("/sentry-cli.properties")) {
      if (inputStream == null) {
        throw new IOException("sentry-cli.properties is missing from the plugin");
      }
      cliProperties.load(inputStream);
    }
    return cliProperties;
  }

  private static @NotNull RepositorySystemSession repositorySession(
      final @NotNull MavenProject mavenProject) throws IOException {
    final @Nullable ProjectBuildingRequest buildingRequest =
        mavenProject.getProjectBuildingRequest();
    final @Nullable RepositorySystemSession session =
        buildingRequest == null ? null : buildingRequest.getRepositorySession();
    if (session == null) {
      throw new IOException("No Maven repository session to resolve the Sentry CLI with");
    }
    return session;
  }

  private static @NotNull DefaultArtifact cliArtifact(
      final @NotNull String version, final @NotNull String classifier) {
    return new DefaultArtifact("io.sentry", "sentry-cli", classifier, "gz", version);
  }

  /** The CLI unpacked next to its artifact, so it shares the artifact's place in the repository. */
  private static @NotNull File unpackedCli(
      final @NotNull File archive,
      final @NotNull String version,
      final @NotNull String classifier) {
    return new File(
        archive.getParentFile(),
        "sentry-" + version + "-" + classifier + (classifier.startsWith("windows") ? ".exe" : ""));
  }

  /** Writes the gunzipped {@code archive} to {@code target} and returns its SHA-256. */
  private static @NotNull String unzip(final @NotNull File archive, final @NotNull Path target)
      throws IOException {
    final @NotNull MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SHA-256 is not available", e);
    }

    try (final @NotNull DigestInputStream compressed =
                new DigestInputStream(new FileInputStream(archive), digest);
        final @NotNull InputStream binary = new GZIPInputStream(compressed)) {
      Files.copy(binary, target, StandardCopyOption.REPLACE_EXISTING);
      final byte[] rest = new byte[8192];
      while (compressed.read(rest) != -1) {
        // The hash has to cover any bytes after the gzip trailer too.
      }
    }

    final @NotNull StringBuilder hex = new StringBuilder();
    for (final byte b : digest.digest()) {
      hex.append(String.format("%02x", b));
    }
    return hex.toString();
  }
}
