package io.sentry.cli;

import org.jetbrains.annotations.NotNull;

public enum CliFailureReason {
  OUTDATED(
      "Hit a non-existing endpoint on Sentry. Most likely you have to update your self-hosted Sentry version to get all of the latest features."),
  ORG_SLUG(
      "An organization and project are required. You might want to provide your Sentry org and project names via the '<org>' and '<project>' configuration options"),
  INVALID_TOKEN(
      "An API request has failed due to an invalid token. Please provide a valid token with required permissions."),
  CLI_V3(
      "The Sentry CLI looks like v3, but this plugin needs Sentry CLI v4. Point '<sentryCliExecutablePath>' or 'cli.executable' in sentry.properties at a v4 binary, or remove them to let the plugin download it."),
  UNKNOWN(
      "An error occurred while executing the Sentry CLI. Please check the detailed log output.");

  private final @NotNull String text;

  CliFailureReason(final @NotNull String text) {
    this.text = text;
  }

  public @NotNull String getText() {
    return text;
  }
}
