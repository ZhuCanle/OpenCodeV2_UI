package com.zhucanle.opencodev2.ide.connection

import com.zhucanle.opencodev2.ide.api.OpenCodeApiClient
import com.zhucanle.opencodev2.ide.terminal.TerminalTextWriter
import com.zhucanle.opencodev2.ide.util.OpenCodeServiceDiscovery
import com.zhucanle.opencodev2.ide.util.ServerAuth
import com.zhucanle.opencodev2.ide.util.ServiceEndpoint
import com.zhucanle.opencodev2.ide.web.OpenCodeWebVirtualFile
import com.zhucanle.opencodev2.ide.web.WebModeSupport

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil

import java.util.concurrent.TimeUnit

/** A local launch has no endpoint until discovery completes. UI choice is independent of transport. */
internal class ConnectionContext(
    val generation: Long,
    val local: Boolean,
    val web: Boolean,
    val directory: String?,
    val endpoint: ServiceEndpoint?,
    val remoteRoot: String? = null,
    val binary: String? = null
)

internal class ConnectionAdapters(
    val ui: (Runnable) -> Unit = { ApplicationManager.getApplication().invokeLater(it) },
    val schedule: (Long, Runnable) -> Unit = { delay, job ->
        if (delay == 0L) AppExecutorUtil.getAppExecutorService().execute(job)
        else AppExecutorUtil.getAppScheduledExecutorService().schedule(job, delay, TimeUnit.MILLISECONDS)
    },
    val binary: (() -> String?)? = null,
    val discover: (String) -> ServiceEndpoint? = OpenCodeServiceDiscovery::discover,
    val openWeb: (Project, ServiceEndpoint, () -> Boolean, () -> Unit) -> OpenCodeWebVirtualFile? =
        { project, endpoint, valid, close ->
            WebModeSupport.openWebTab(project, endpoint.host, endpoint.port, endpoint.password, valid, close)
        },
    val client: (ServiceEndpoint) -> OpenCodeApiClient = {
        OpenCodeApiClient(it.host, it.port, ServerAuth.DEFAULT_USERNAME, it.password)
    },
    val writer: (() -> TerminalTextWriter?)? = null
)
