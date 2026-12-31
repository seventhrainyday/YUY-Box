package com.yuybox.app.service

import com.yuybox.app.engine.EngineSession
import com.yuybox.core.model.AppSettings
import java.io.File

/** Start, reload and rollback must use the probe and outbound tags from the same configuration. */
internal fun ActiveMeta.toEngineSession(
    config: String,
    settings: AppSettings,
    filesDir: File,
    activeDir: File,
): EngineSession = EngineSession(
    engine = engine,
    config = config,
    format = format,
    configPath = File(activeDir, ActiveMeta.configFileName(format)).absolutePath,
    workingDir = filesDir.absolutePath,
    settings = settings,
    profileTags = profileTags,
    tagProfiles = tagProfiles,
    finalTag = finalTag,
    chainHopTags = chainHopTags,
    chainHopProfiles = chainHopProfiles,
    groupTags = groupTags,
    routeProbe = privateProbe(settings),
)
