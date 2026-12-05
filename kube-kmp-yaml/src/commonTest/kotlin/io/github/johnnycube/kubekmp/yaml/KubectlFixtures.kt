package io.github.johnnycube.kubekmp.yaml

/** Objects and their kubectl v1.37.3 renderings, regenerated with the commands in each KDoc. All secrets are fake. */
internal object Kubectl {
    /** A Deployment as the API server returns it (server key order, with managedFields). */
    val DEPLOYMENT_JSON: String = """
        {
          "kind": "Deployment",
          "apiVersion": "apps/v1",
          "metadata": {
            "name": "web",
            "namespace": "shop",
            "uid": "6f1c2a3b-1111-4000-8000-000000000001",
            "resourceVersion": "4200017",
            "generation": 3,
            "creationTimestamp": "2026-11-30T09:12:00Z",
            "labels": {
              "app.kubernetes.io/name": "web",
              "tier": "frontend",
              "enabled": "yes",
              "version": "1.20"
            },
            "annotations": {
              "deployment.kubernetes.io/revision": "3",
              "kubectl.kubernetes.io/last-applied-configuration": "{\"kind\":\"Deployment\",\"metadata\":{\"name\":\"web\"}}\n",
              "example.com/motd": "Welcome!\n  Indented second line\nthird line"
            },
            "managedFields": [
              {
                "manager": "kubectl-client-side-apply",
                "operation": "Update",
                "apiVersion": "apps/v1",
                "time": "2026-11-30T09:12:00Z",
                "fieldsType": "FieldsV1",
                "fieldsV1": {
                  "f:metadata": {
                    "f:labels": {
                      ".": {},
                      "f:tier": {}
                    }
                  },
                  "f:spec": {
                    "f:replicas": {}
                  }
                }
              }
            ]
          },
          "spec": {
            "replicas": 3,
            "selector": {
              "matchLabels": {
                "app.kubernetes.io/name": "web"
              }
            },
            "template": {
              "metadata": {
                "creationTimestamp": null,
                "labels": {
                  "app.kubernetes.io/name": "web"
                }
              },
              "spec": {
                "containers": [
                  {
                    "name": "web",
                    "image": "registry.example.com/shop/web:1.4.0",
                    "args": [
                      "--port=8080",
                      "-v=2",
                      "*"
                    ],
                    "ports": [
                      {
                        "name": "http",
                        "containerPort": 8080,
                        "protocol": "TCP"
                      }
                    ],
                    "env": [
                      {
                        "name": "FEATURE_FLAG",
                        "value": "on"
                      },
                      {
                        "name": "MODE",
                        "value": "0777"
                      },
                      {
                        "name": "RATIO",
                        "value": "1e3"
                      },
                      {
                        "name": "EMPTY",
                        "value": ""
                      },
                      {
                        "name": "NOTHING",
                        "value": "null"
                      },
                      {
                        "name": "SCRIPT",
                        "value": "#!/bin/sh\nset -eu\nexec /app/web \"${'$'}@\"\n"
                      }
                    ],
                    "resources": {
                      "limits": {
                        "cpu": "500m",
                        "memory": "512Mi"
                      },
                      "requests": {
                        "cpu": "100m",
                        "memory": "128Mi"
                      }
                    },
                    "terminationMessagePath": "/dev/termination-log",
                    "terminationMessagePolicy": "File",
                    "imagePullPolicy": "IfNotPresent"
                  }
                ],
                "restartPolicy": "Always",
                "terminationGracePeriodSeconds": 30,
                "dnsPolicy": "ClusterFirst",
                "securityContext": {},
                "schedulerName": "default-scheduler",
                "tolerations": [
                  {
                    "key": "node-role.kubernetes.io/control-plane",
                    "operator": "Exists",
                    "effect": "NoSchedule"
                  }
                ]
              }
            },
            "strategy": {
              "type": "RollingUpdate",
              "rollingUpdate": {
                "maxUnavailable": "25%",
                "maxSurge": "25%"
              }
            },
            "revisionHistoryLimit": 10,
            "progressDeadlineSeconds": 600
          },
          "status": {
            "observedGeneration": 3,
            "replicas": 3,
            "updatedReplicas": 3,
            "readyReplicas": 3,
            "availableReplicas": 3,
            "conditions": [
              {
                "type": "Available",
                "status": "True",
                "lastUpdateTime": "2026-11-30T09:13:00Z",
                "lastTransitionTime": "2026-11-30T09:13:00Z",
                "reason": "MinimumReplicasAvailable",
                "message": "Deployment has minimum availability."
              }
            ]
          }
        }
    """.trimIndent()

    /** `kubectl patch --local -f deployment.json --type=merge -p '{}' -o yaml` (kubectl v1.37.3) for [DEPLOYMENT_JSON]. */
    val DEPLOYMENT_KUBECTL_YAML: String = """
        apiVersion: apps/v1
        kind: Deployment
        metadata:
          annotations:
            deployment.kubernetes.io/revision: "3"
            example.com/motd: |-
              Welcome!
                Indented second line
              third line
            kubectl.kubernetes.io/last-applied-configuration: |
              {"kind":"Deployment","metadata":{"name":"web"}}
          creationTimestamp: "2026-11-30T09:12:00Z"
          generation: 3
          labels:
            app.kubernetes.io/name: web
            enabled: "yes"
            tier: frontend
            version: "1.20"
          name: web
          namespace: shop
          resourceVersion: "4200017"
          uid: 6f1c2a3b-1111-4000-8000-000000000001
        spec:
          progressDeadlineSeconds: 600
          replicas: 3
          revisionHistoryLimit: 10
          selector:
            matchLabels:
              app.kubernetes.io/name: web
          strategy:
            rollingUpdate:
              maxSurge: 25%
              maxUnavailable: 25%
            type: RollingUpdate
          template:
            metadata:
              creationTimestamp: null
              labels:
                app.kubernetes.io/name: web
            spec:
              containers:
              - args:
                - --port=8080
                - -v=2
                - '*'
                env:
                - name: FEATURE_FLAG
                  value: "on"
                - name: MODE
                  value: "0777"
                - name: RATIO
                  value: "1e3"
                - name: EMPTY
                  value: ""
                - name: NOTHING
                  value: "null"
                - name: SCRIPT
                  value: |
                    #!/bin/sh
                    set -eu
                    exec /app/web "${'$'}@"
                image: registry.example.com/shop/web:1.4.0
                imagePullPolicy: IfNotPresent
                name: web
                ports:
                - containerPort: 8080
                  name: http
                  protocol: TCP
                resources:
                  limits:
                    cpu: 500m
                    memory: 512Mi
                  requests:
                    cpu: 100m
                    memory: 128Mi
                terminationMessagePath: /dev/termination-log
                terminationMessagePolicy: File
              dnsPolicy: ClusterFirst
              restartPolicy: Always
              schedulerName: default-scheduler
              securityContext: {}
              terminationGracePeriodSeconds: 30
              tolerations:
              - effect: NoSchedule
                key: node-role.kubernetes.io/control-plane
                operator: Exists
        status:
          availableReplicas: 3
          conditions:
          - lastTransitionTime: "2026-11-30T09:13:00Z"
            lastUpdateTime: "2026-11-30T09:13:00Z"
            message: Deployment has minimum availability.
            reason: MinimumReplicasAvailable
            status: "True"
            type: Available
          observedGeneration: 3
          readyReplicas: 3
          replicas: 3
          updatedReplicas: 3
    """.trimIndent() + "\n"

    /** A Secret as the API server returns it. The data is fake. */
    val SECRET_JSON: String = """
        {
          "kind": "Secret",
          "apiVersion": "v1",
          "metadata": {
            "name": "db-credentials",
            "namespace": "shop",
            "uid": "6f1c2a3b-2222-4000-8000-000000000002",
            "resourceVersion": "4200100",
            "creationTimestamp": "2026-11-30T09:10:00Z",
            "labels": {
              "app.kubernetes.io/name": "db"
            },
            "annotations": {
              "kubectl.kubernetes.io/last-applied-configuration": "{\"apiVersion\":\"v1\",\"kind\":\"Secret\",\"type\":\"Opaque\"}\n"
            }
          },
          "data": {
            "password": "RkFLRS1QQVNTV09SRA==",
            "username": "YWRtaW4=",
            "ca.crt": "LS0tLS1CRUdJTiBDRVJUSUZJQ0FURS0tLS0tCkZBS0UtTk9ULUEtQ0VSVElGSUNBVEUKLS0tLS1FTkQgQ0VSVElGSUNBVEUtLS0tLQo="
          },
          "type": "Opaque"
        }
    """.trimIndent()

    /** kubectl's rendering of [SECRET_JSON], produced like [DEPLOYMENT_KUBECTL_YAML]. */
    val SECRET_KUBECTL_YAML: String = """
        apiVersion: v1
        data:
          ca.crt: LS0tLS1CRUdJTiBDRVJUSUZJQ0FURS0tLS0tCkZBS0UtTk9ULUEtQ0VSVElGSUNBVEUKLS0tLS1FTkQgQ0VSVElGSUNBVEUtLS0tLQo=
          password: RkFLRS1QQVNTV09SRA==
          username: YWRtaW4=
        kind: Secret
        metadata:
          annotations:
            kubectl.kubernetes.io/last-applied-configuration: |
              {"apiVersion":"v1","kind":"Secret","type":"Opaque"}
          creationTimestamp: "2026-11-30T09:10:00Z"
          labels:
            app.kubernetes.io/name: db
          name: db-credentials
          namespace: shop
          resourceVersion: "4200100"
          uid: 6f1c2a3b-2222-4000-8000-000000000002
        type: Opaque
    """.trimIndent() + "\n"

    /** Every scalar form whose meaning differs between YAML readers. */
    val SCALARS_YAML: String = """
        apiVersion: example.com/v1
        kind: Widget
        metadata:
          name: scalars
          labels:
            quoted-on: "on"
            single-yes: 'yes'
        spec:
          bools: [yes, Yes, YES, no, No, NO, on, On, ON, off, Off, OFF, y, Y, n, N, true, True, TRUE, false, False, FALSE]
          nulls: [null, Null, NULL, ~, ]
          empty:
          octal: 0644
          octal2: 0o17
          hex: 0x1F
          binary: 0b101
          underscore: 1_000
          plus: +12
          minus: -7
          dot: .5
          exp: 1e3
          float: 1.5
          floatOne: 1.0
          version: 1.20
          eight: 08
          timestamp: 2024-01-01T00:00:00Z
          date: 2024-01-01
          sexagesimal: 1:20
          quotedNumber: "8080"
          singleTrue: 'true'
          literal: |
            line1
              line2
          folded: >
            folded
            text
          keep: |+
            kept

          strip: |-
            stripped
          strTag: !!str 0644
          intTag: !!int "42"
          anchors:
            base: &base {cpu: 100m, memory: 64Mi}
            copy: *base
            merged:
              <<: *base
              memory: 128Mi
            mergedList:
              <<: [{a: 1}, {a: 2, b: 2}]
              c: 3
          unicode: "héllo ✓"
          escapes: "tab\there"
          multiline plain: this is
            folded plain
    """.trimIndent()

    /** `kubectl patch --local -f scalars.yaml --type=merge -p '{}' -o json` (kubectl v1.37.3) for [SCALARS_YAML]. */
    val SCALARS_KUBECTL_JSON: String = """
        {
          "apiVersion": "example.com/v1",
          "kind": "Widget",
          "metadata": {
            "labels": {
              "quoted-on": "on",
              "single-yes": "yes"
            },
            "name": "scalars"
          },
          "spec": {
            "anchors": {
              "base": {
                "cpu": "100m",
                "memory": "64Mi"
              },
              "copy": {
                "cpu": "100m",
                "memory": "64Mi"
              },
              "merged": {
                "cpu": "100m",
                "memory": "128Mi"
              },
              "mergedList": {
                "a": 1,
                "b": 2,
                "c": 3
              }
            },
            "binary": 5,
            "bools": [
              true,
              true,
              true,
              false,
              false,
              false,
              true,
              true,
              true,
              false,
              false,
              false,
              true,
              true,
              false,
              false,
              true,
              true,
              true,
              false,
              false,
              false
            ],
            "date": "2024-01-01",
            "dot": 0.5,
            "eight": 8,
            "empty": null,
            "escapes": "tab\there",
            "exp": 1000,
            "float": 1.5,
            "floatOne": 1,
            "folded": "folded text\n",
            "hex": 31,
            "intTag": 42,
            "keep": "kept\n\n",
            "literal": "line1\n  line2\n",
            "minus": -7,
            "multiline plain": "this is folded plain",
            "nulls": [
              null,
              null,
              null,
              null
            ],
            "octal": 420,
            "octal2": 15,
            "plus": 12,
            "quotedNumber": "8080",
            "sexagesimal": "1:20",
            "singleTrue": "true",
            "strTag": "0644",
            "strip": "stripped",
            "timestamp": "2024-01-01T00:00:00Z",
            "underscore": 1000,
            "unicode": "héllo ✓",
            "version": 1.2
          }
        }
    """.trimIndent()
}
