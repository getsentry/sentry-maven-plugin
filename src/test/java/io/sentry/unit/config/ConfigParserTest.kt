package io.sentry.unit.config

import io.sentry.Constants.SENTRY_GROUP_ID
import io.sentry.Constants.SENTRY_PLUGIN_ARTIFACT_ID
import io.sentry.config.ConfigParser
import org.apache.maven.model.Build
import org.apache.maven.model.Plugin
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3DomBuilder
import org.junit.jupiter.api.Test
import java.io.StringReader
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConfigParserTest {
    private fun projectWithConfiguration(configuration: String): MavenProject {
        val plugin = Plugin()
        plugin.groupId = SENTRY_GROUP_ID
        plugin.artifactId = SENTRY_PLUGIN_ARTIFACT_ID
        plugin.configuration = Xpp3DomBuilder.build(StringReader("<configuration>$configuration</configuration>"))
        val project = MavenProject()
        project.build = Build()
        project.build.addPlugin(plugin)
        return project
    }

    @Test
    fun `reads sentryCliExecutablePath`() {
        val project = projectWithConfiguration("<sentryCliExecutablePath>/opt/sentry</sentryCliExecutablePath>")

        assertEquals("/opt/sentry", ConfigParser().parseConfig(project).sentryCliExecutablePath)
    }

    @Test
    fun `sentryCliExecutablePath is null when not configured`() {
        val project = projectWithConfiguration("<org>sentry</org>")

        assertNull(ConfigParser().parseConfig(project).sentryCliExecutablePath)
    }
}
