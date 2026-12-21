package io.sentry.cli;

import static io.sentry.SentryCliProvider.getCliPath;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.maven.plugin.MojoExecutionException;
import org.apache.maven.project.MavenProject;
import org.eclipse.aether.RepositorySystem;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class SentryCliRunner {

  private static Logger logger = LoggerFactory.getLogger(SentryCliRunner.class);

  private static final @NotNull AtomicBoolean warnedAboutSentryProperties = new AtomicBoolean();

  private final boolean debugSentryCli;
  private final @Nullable String sentryCliExecutablePath;
  private final @Nullable String org;
  private final @Nullable String project;
  private final @Nullable String url;
  private final @Nullable String authToken;
  private final @NotNull MavenProject mavenProject;
  private final @NotNull RepositorySystem repositorySystem;

  public SentryCliRunner(
      final boolean debugSentryCli,
      final @Nullable String sentryCliExecutablePath,
      final @Nullable String org,
      final @Nullable String project,
      final @Nullable String url,
      final @Nullable String authToken,
      final @NotNull MavenProject mavenProject,
      final @NotNull RepositorySystem repositorySystem) {
    this.debugSentryCli = debugSentryCli;
    this.sentryCliExecutablePath = sentryCliExecutablePath;
    this.org = org;
    this.project = project;
    this.url = url;
    this.authToken = authToken;
    this.mavenProject = mavenProject;
    this.repositorySystem = repositorySystem;
  }

  /**
   * Runs the Sentry CLI with the given arguments and returns its combined stdout and stderr output.
   *
   * <p>The CLI is executed directly, without a shell, and each argument is passed as a separate
   * argv entry, so arguments must not be quoted or escaped. The org, project, URL and auth token
   * are passed via environment variables of the child process only, as Sentry CLI v4 has no flags
   * for the URL and the auth token. This way the token does not show up in process listings and is
   * not written to any file.
   */
  public @Nullable String runSentryCli(final @NotNull List<String> args, final boolean failOnError)
      throws MojoExecutionException {
    if (System.getenv("SENTRY_PROPERTIES") != null
        && !warnedAboutSentryProperties.getAndSet(true)) {
      logger.warn(
          "SENTRY_PROPERTIES is set, but Sentry CLI v4 does not read properties files. Configure"
              + " <org>, <project>, <url> and <authToken> in the plugin configuration, or set"
              + " SENTRY_ORG, SENTRY_PROJECT, SENTRY_URL and SENTRY_AUTH_TOKEN instead.");
    }

    final @NotNull List<String> command = new ArrayList<>();
    try {
      command.add(getCliPath(mavenProject, sentryCliExecutablePath, repositorySystem));
    } catch (IOException e) {
      logger.error("Error while attempting to resolve Sentry CLI: ", e);
      throw new MojoExecutionException(
          "Failed to resolve Sentry CLI. Set <sentryCliExecutablePath> to a Sentry CLI v4 binary"
              + " to use it instead.",
          e);
    }
    command.addAll(args);

    final @NotNull ProcessBuilder processBuilder =
        new ProcessBuilder(command).directory(mavenProject.getBasedir()).redirectErrorStream(true);
    final @NotNull Map<String, String> environment = processBuilder.environment();
    environment.put("SENTRY_CLI_NO_UPDATE_CHECK", "1");
    if (org != null) {
      environment.put("SENTRY_ORG", org);
    }
    if (project != null) {
      environment.put("SENTRY_PROJECT", project);
    }
    if (url != null) {
      environment.put("SENTRY_URL", url);
    }
    if (authToken != null) {
      environment.put("SENTRY_AUTH_TOKEN", authToken);
      // Like v3's --auth-token, a configured token wins over a login stored by `sentry auth login`.
      environment.put("SENTRY_FORCE_ENV_TOKEN", "1");
    }

    final @NotNull String output;
    final int exitCode;
    try {
      final @NotNull Process process = processBuilder.start();
      output = readFully(process.getInputStream());
      exitCode = process.waitFor();
    } catch (IOException e) {
      logger.error("Error while attempting to run Sentry CLI: ", e);
      throw new MojoExecutionException("Failed to run Sentry CLI", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new MojoExecutionException("Interrupted while running Sentry CLI", e);
    }

    if (exitCode != 0 && failOnError) {
      logger.error("Sentry CLI exited with code {}", exitCode);
      throw new SentryCliException(failureReasonFromCliOutput(output));
    }

    if (debugSentryCli) {
      logger.info(output);
    }
    return output;
  }

  private static @NotNull String readFully(final @NotNull InputStream inputStream)
      throws IOException {
    try (final @NotNull InputStream in = inputStream) {
      final @NotNull ByteArrayOutputStream out = new ByteArrayOutputStream();
      final byte[] buffer = new byte[8192];
      int read;
      while ((read = in.read(buffer)) != -1) {
        out.write(buffer, 0, read);
      }
      return new String(out.toByteArray(), Charset.defaultCharset());
    }
  }

  private @NotNull CliFailureReason failureReasonFromCliOutput(final @NotNull String outputString) {
    logger.error(outputString);

    if (outputString.contains("unexpected argument '--no-wait'")) {
      return CliFailureReason.CLI_V3;
    }
    if (outputString.contains("404 Not Found")) {
      return CliFailureReason.OUTDATED;
    }
    if (outputString.contains("Could not auto-detect organization and project")) {
      return CliFailureReason.ORG_SLUG;
    }
    if (outputString.contains("401 Unauthorized")) {
      return CliFailureReason.INVALID_TOKEN;
    }
    return CliFailureReason.UNKNOWN;
  }
}
