package com.bennyhuo.kift.driver

import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import java.nio.file.Path

/**
 * Starts the localhost-only IDE test driver bridge when `-Dkift.e2e.readyFile=...` is supplied.
 * Completely dormant otherwise.
 */
class KiftIdeDriverBootstrap : AppLifecycleListener {
    override fun appFrameCreated(commandLineArgs: MutableList<String>) {
        val readyFile = System.getProperty("kift.e2e.readyFile")?.trim().orEmpty()
        if (readyFile.isNotEmpty()) {
            KiftIdeDriverServer.ensureStarted(Path.of(readyFile))
        }
    }

    override fun appWillBeClosed(isRestart: Boolean) {
        KiftIdeDriverServer.stop()
    }
}

class KiftIdeDriverProjectActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        val readyFile = System.getProperty("kift.e2e.readyFile")?.trim().orEmpty()
        if (readyFile.isNotEmpty()) {
            runCatching {
                com.intellij.ide.trustedProjects.TrustedProjects.setProjectTrusted(project, true)
            }
            KiftIdeDriverServer.ensureStarted(Path.of(readyFile))
            KiftIdeDriverServer.registerProject(project)
        }
    }
}
