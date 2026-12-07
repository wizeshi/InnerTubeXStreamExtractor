package dev.wizeshi.innertubex.service

import com.metrolist.innertubex.InnerTubeLogEvent
import com.metrolist.innertubex.InnerTubeLogLevel
import com.metrolist.innertubex.InnerTubeLogger
import org.slf4j.LoggerFactory

/**
 * Bridges InnertubeX diagnostic log events to SLF4J (configured to write strictly to stderr).
 */
class Slf4jInnerTubeLogger : InnerTubeLogger {
    override fun log(event: InnerTubeLogEvent) {
        val logger = LoggerFactory.getLogger("InnerTubeX.${event.tag}")
        val mediaPrefix = event.mediaId?.let { "[$it] " } ?: ""
        val detailsSuffix = if (event.details.isEmpty()) "" else " ${event.details}"
        val line = "$mediaPrefix${event.message}$detailsSuffix"
        when (event.level) {
            InnerTubeLogLevel.DEBUG -> logger.debug(line)
            InnerTubeLogLevel.INFO -> logger.info(line)
            InnerTubeLogLevel.WARN -> logger.warn(line)
            InnerTubeLogLevel.ERROR -> logger.error(line)
        }
    }
}
