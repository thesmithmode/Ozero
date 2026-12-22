package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore

/** Runtime orchestration tests do not provide the packaged Linux rule-set bundle. */
internal fun desktopPolicyTestStore(file: Path = DesktopPaths.current.routingPolicy()): DesktopRoutingPolicyStore =
    DesktopRoutingPolicyStore(file).apply {
        if (!Files.exists(file)) save(DesktopRoutingPolicyStore.defaultPolicy())
    }
