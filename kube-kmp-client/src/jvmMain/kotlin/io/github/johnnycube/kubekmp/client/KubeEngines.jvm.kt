package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.transport.EnginePool
import io.github.johnnycube.kubekmp.transport.OkHttpEngineFactory
import io.github.johnnycube.kubekmp.transport.PlainHttpEngineFactory

/** OkHttp for TLS clusters, CIO for opted-in http clusters. */
public actual fun KubeEngines.Companion.platformDefault(): KubeEngines =
    KubeEngines(tls = EnginePool(OkHttpEngineFactory()), plainHttp = EnginePool(PlainHttpEngineFactory()))
