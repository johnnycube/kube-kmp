package io.github.johnnycube.kubekmp.yaml

/**
 * Which plain (unquoted) scalars become booleans, numbers and null. Quoted and block scalars are always strings,
 * whatever the schema.
 */
public enum class YamlSchema {
    /**
     * As kubectl and client-go read YAML (`sigs.k8s.io/yaml` on go-yaml v2), so a kubeconfig or manifest means the
     * same here as in kubectl: YAML 1.1 booleans (`yes`, `no`, `on`, `off`, `y`, `n` in three casings), `0777` is
     * octal, `0b101` binary, `1_000` is 1000, merge keys `<<` are applied, timestamps stay strings.
     *
     * Deliberate deviations from kubectl: duplicate keys are an error instead of "last wins" (a kubeconfig whose
     * second `server:` silently wins is a smuggling vector), integers beyond 64 bits keep their exact digits instead
     * of being rounded through float64, mapping keys keep their text (kubectl turns a key `on:` into `"true"`), and
     * custom tags are rejected instead of ignored.
     */
    Kubernetes,

    /** The YAML 1.2 core schema: only `true` and `false` are booleans, `0o17` is octal, `<<` is an ordinary key. */
    Core,
}
