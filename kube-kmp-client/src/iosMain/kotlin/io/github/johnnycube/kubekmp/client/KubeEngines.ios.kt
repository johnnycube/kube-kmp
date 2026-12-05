package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.transport.DarwinEngineFactory
import io.github.johnnycube.kubekmp.transport.EnginePool

/** Darwin for TLS clusters. No plain http engine: see `DarwinEngineFactory`. */
public actual fun KubeEngines.Companion.platformDefault(): KubeEngines = KubeEngines(tls = EnginePool(DarwinEngineFactory()))
