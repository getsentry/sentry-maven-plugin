package io.sentry;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Properties;
import java.util.Scanner;
import java.util.zip.GZIPInputStream;
import org.apache.maven.artifact.repository.ArtifactRepository;
import org.apache.maven.project.MavenProject;
import org.apache.maven.project.ProjectBuildingRequest;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds the Sentry CLI to run. Unless a path is configured, the CLI for the host is downloaded
 * once, checked against the SHA-256 pinned in {@code sentry-cli.properties}, and cached in the
 * local Maven repository.
 */
public class SentryCliProvider {

  private static final @NotNull Logger logger = LoggerFactory.getLogger(SentryCliProvider.class);

  private static final @NotNull String DOWNLOAD_BASE_URL =
      "https://downloads.sentry-cdn.com/sentry-cli/";
  private static final int CONNECT_TIMEOUT_MS = 30_000;
  private static final int READ_TIMEOUT_MS = 60_000;

  public static @NotNull String getCliPath(
      final @NotNull MavenProject mavenProject, final @Nullable String cliPathParameter)
      throws IOException {
    if (cliPathParameter != null && !cliPathParameter.isEmpty()) {
      return cliPathParameter;
    }

    final @Nullable String pathFromProperties = searchCliInPropertiesFile(mavenProject);

    if (pathFromProperties != null && !pathFromProperties.isEmpty()) {
      logger.info("Cli found in sentry properties, using " + pathFromProperties);
      return pathFromProperties;
    }

    final @Nullable String assetName = getAssetName();
    if (assetName == null) {
      logger.warn(
          "Sentry CLI v4 has no build for {} {}, running `sentry` from the PATH. Set"
              + " <sentryCliExecutablePath> to use another Sentry CLI v4 binary.",
          System.getProperty("os.name"),
          System.getProperty("os.arch"));
      return "sentry";
    }

    return downloadCli(localRepositoryDir(mavenProject), assetName).getAbsolutePath();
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

  /** The release asset name of the CLI for this host, such as {@code sentry-linux-x64}. */
  private static @Nullable String getAssetName() {
    final @NotNull String osName = System.getProperty("os.name").toLowerCase(Locale.ROOT);
    final @NotNull String osArch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);

    final @NotNull String arch;
    if (osArch.equals("amd64") || osArch.equals("x86_64")) {
      arch = "x64";
    } else if (osArch.equals("aarch64") || osArch.equals("arm64")) {
      arch = "arm64";
    } else {
      return null;
    }

    if (osName.contains("mac")) {
      return "sentry-darwin-" + arch;
    }
    if (osName.contains("linux")) {
      return "sentry-linux-" + arch + (isMusl(arch) ? "-musl" : "");
    }
    if (osName.contains("win")) {
      return "sentry-windows-" + arch + ".exe";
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
    final String loaderArch = "x64".equals(arch) ? "x86_64" : "aarch64";
    return new File("/lib/ld-musl-" + loaderArch + ".so.1").isFile();
  }

  private static @NotNull File localRepositoryDir(final @NotNull MavenProject mavenProject) {
    final @Nullable ProjectBuildingRequest request = mavenProject.getProjectBuildingRequest();
    final @Nullable ArtifactRepository localRepository =
        request == null ? null : request.getLocalRepository();
    if (localRepository != null) {
      return new File(localRepository.getBasedir());
    }
    return new File(System.getProperty("user.home"), ".m2/repository");
  }

  private static synchronized @NotNull File downloadCli(
      final @NotNull File localRepositoryDir, final @NotNull String assetName) throws IOException {
    final @NotNull Properties cliProperties = new Properties();
    try (final @Nullable InputStream inputStream =
            SentryCliProvider.class.getResourceAsStream("/sentry-cli.properties")) {
      if (inputStream == null) {
        throw new IOException("sentry-cli.properties is missing from the plugin");
      }
      cliProperties.load(inputStream);
    }
    final @NotNull String version = cliProperties.getProperty("version");
    final @NotNull String downloadName = assetName + ".gz";
    final @Nullable String expectedSha256 = cliProperties.getProperty(downloadName);
    if (expectedSha256 == null) {
      throw new IOException("No pinned SHA-256 for " + downloadName);
    }

    final @NotNull File cacheDir = new File(localRepositoryDir, "io/sentry/sentry-cli/" + version);
    final @NotNull File cli = new File(cacheDir, assetName);
    if (cli.isFile()) {
      return cli;
    }

    Files.createDirectories(cacheDir.toPath());
    final @NotNull URL url = new URL(DOWNLOAD_BASE_URL + version + "/" + downloadName);
    logger.info("Downloading Sentry CLI {} from {} to {}", version, url, cli);

    final @NotNull Path tempFile = Files.createTempFile(cacheDir.toPath(), assetName, ".tmp");
    try {
      final @NotNull String actualSha256 = downloadAndUnzip(url, tempFile);
      if (!actualSha256.equalsIgnoreCase(expectedSha256)) {
        throw new IOException(
            "SHA-256 of "
                + url
                + " is "
                + actualSha256
                + ", expected "
                + expectedSha256
                + ". Not using the download.");
      }
      if (!tempFile.toFile().setExecutable(true)) {
        throw new IOException("Failed to make " + tempFile + " executable");
      }
      try {
        Files.move(tempFile, cli.toPath(), StandardCopyOption.ATOMIC_MOVE);
      } catch (FileAlreadyExistsException e) {
        // Another build downloaded and verified the same file in the meantime.
      }
    } finally {
      Files.deleteIfExists(tempFile);
    }
    return cli;
  }

  /** Writes the gunzipped download to {@code target} and returns the SHA-256 of the download. */
  private static @NotNull String downloadAndUnzip(
      final @NotNull URL url, final @NotNull Path target) throws IOException {
    final @NotNull MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IOException("SHA-256 is not available", e);
    }

    final @NotNull HttpURLConnection connection = (HttpURLConnection) url.openConnection();
    connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
    connection.setReadTimeout(READ_TIMEOUT_MS);
    try {
      final int status = connection.getResponseCode();
      if (status != HttpURLConnection.HTTP_OK) {
        throw new IOException("Downloading " + url + " failed with HTTP status " + status);
      }
      try (final @NotNull DigestInputStream download =
                  new DigestInputStream(connection.getInputStream(), digest);
          final @NotNull InputStream binary = new GZIPInputStream(download)) {
        Files.copy(binary, target, StandardCopyOption.REPLACE_EXISTING);
        final byte[] rest = new byte[8192];
        while (download.read(rest) != -1) {
          // The hash has to cover any bytes after the gzip trailer too.
        }
      }
    } finally {
      connection.disconnect();
    }

    final @NotNull StringBuilder hex = new StringBuilder();
    for (final byte b : digest.digest()) {
      hex.append(String.format("%02x", b));
    }
    return hex.toString();
  }
}
