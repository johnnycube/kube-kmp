package io.github.johnnycube.kubekmp.config.golden

/**
 * Kubeconfigs as the tools of each distribution and cloud write them (layout, key order, indentation and field set
 * as of December 2026), with fake certificates, keys and tokens. The M1-8 golden inputs.
 */
internal object Kubeconfigs {
    /** `/etc/rancher/k3s/k3s.yaml` on a k3s server. */
    val K3S = """
        apiVersion: v1
        clusters:
        - cluster:
            certificate-authority-data: ${Pem.certificate("k3s-server-ca")}
            server: https://127.0.0.1:6443
          name: default
        contexts:
        - context:
            cluster: default
            user: default
          name: default
        current-context: default
        kind: Config
        preferences: {}
        users:
        - name: default
          user:
            client-certificate-data: ${Pem.certificate("system:admin")}
            client-key-data: ${Pem.ecKey("system:admin")}
    """.trimIndent()

    /** `k3d kubeconfig get dev`: the API port is published on all interfaces of the Docker host. */
    val K3D = """
        ---
        apiVersion: v1
        clusters:
        - cluster:
            certificate-authority-data: ${Pem.certificate("k3d-dev-ca")}
            server: https://0.0.0.0:41245
          name: k3d-dev
        contexts:
        - context:
            cluster: k3d-dev
            user: admin@k3d-dev
          name: k3d-dev
        current-context: k3d-dev
        kind: Config
        preferences: {}
        users:
        - name: admin@k3d-dev
          user:
            client-certificate-data: ${Pem.certificate("admin@k3d-dev")}
            client-key-data: ${Pem.ecKey("admin@k3d-dev")}
    """.trimIndent()

    /** `talosctl kubeconfig`: go-yaml v3 layout with four-space sequence indentation and a default namespace. */
    val TALOS = """
        apiVersion: v1
        kind: Config
        clusters:
            - name: homelab
              cluster:
                server: https://192.0.2.50:6443
                certificate-authority-data: ${Pem.certificate("talos-kubernetes-ca")}
        users:
            - name: admin@homelab
              user:
                client-certificate-data: ${Pem.certificate("admin@homelab")}
                client-key-data: ${Pem.pkcs8Key("admin@homelab")}
        contexts:
            - context:
                cluster: homelab
                namespace: default
                user: admin@homelab
              name: admin@homelab
        current-context: admin@homelab
    """.trimIndent()

    /** `/etc/kubernetes/admin.conf` written by `kubeadm init`, behind a load balancer name. */
    val KUBEADM = """
        apiVersion: v1
        clusters:
        - cluster:
            certificate-authority-data: ${Pem.certificate("kubernetes")}
            server: https://k8s-api.corp.example.com:6443
          name: kubernetes
        contexts:
        - context:
            cluster: kubernetes
            user: kubernetes-admin
          name: kubernetes-admin@kubernetes
        current-context: kubernetes-admin@kubernetes
        kind: Config
        users:
        - name: kubernetes-admin
          user:
            client-certificate-data: ${Pem.certificate("kubernetes-admin")}
            client-key-data: ${Pem.rsaKey("kubernetes-admin")}
    """.trimIndent()

    /** `aws eks update-kubeconfig --name prod --region eu-central-1 --role-arn ... --profile platform-admin`. */
    val EKS = """
        apiVersion: v1
        clusters:
        - cluster:
            certificate-authority-data: ${Pem.certificate("eks-prod")}
            server: https://0123456789ABCDEF0123456789ABCDEF.gr7.eu-central-1.eks.amazonaws.com
          name: arn:aws:eks:eu-central-1:123456789012:cluster/prod
        contexts:
        - context:
            cluster: arn:aws:eks:eu-central-1:123456789012:cluster/prod
            user: arn:aws:eks:eu-central-1:123456789012:cluster/prod
          name: arn:aws:eks:eu-central-1:123456789012:cluster/prod
        current-context: arn:aws:eks:eu-central-1:123456789012:cluster/prod
        kind: Config
        preferences: {}
        users:
        - name: arn:aws:eks:eu-central-1:123456789012:cluster/prod
          user:
            exec:
              apiVersion: client.authentication.k8s.io/v1beta1
              args:
              - --region
              - eu-central-1
              - eks
              - get-token
              - --cluster-name
              - prod
              - --output
              - json
              - --role-arn
              - arn:aws:iam::123456789012:role/eks-admin
              command: aws
              env:
              - name: AWS_PROFILE
                value: platform-admin
    """.trimIndent()

    /** `gcloud container clusters get-credentials prod --region europe-west3` with the auth plugin. */
    val GKE = """
        apiVersion: v1
        clusters:
        - cluster:
            certificate-authority-data: ${Pem.certificate("gke-prod")}
            server: https://203.0.113.7
          name: gke_acme-prod_europe-west3_prod
        contexts:
        - context:
            cluster: gke_acme-prod_europe-west3_prod
            user: gke_acme-prod_europe-west3_prod
          name: gke_acme-prod_europe-west3_prod
        current-context: gke_acme-prod_europe-west3_prod
        kind: Config
        preferences: {}
        users:
        - name: gke_acme-prod_europe-west3_prod
          user:
            exec:
              apiVersion: client.authentication.k8s.io/v1beta1
              command: gke-gcloud-auth-plugin
              installHint: Install gke-gcloud-auth-plugin for use with kubectl by following
                https://cloud.google.com/kubernetes-engine/docs/how-to/cluster-access-for-kubectl#install_plugin
              provideClusterInfo: true
    """.trimIndent()

    /** `az aks get-credentials` for a cluster with Entra ID integration: Azure kubelogin with device code login. */
    val AKS = """
        apiVersion: v1
        clusters:
        - cluster:
            certificate-authority-data: ${Pem.certificate("aks-prod")}
            server: https://aks-prod-dns-1a2b3c4d.hcp.westeurope.azmk8s.io:443
          name: aks-prod
        contexts:
        - context:
            cluster: aks-prod
            user: clusterUser_rg-prod_aks-prod
          name: aks-prod
        current-context: aks-prod
        kind: Config
        preferences: {}
        users:
        - name: clusterUser_rg-prod_aks-prod
          user:
            exec:
              apiVersion: client.authentication.k8s.io/v1beta1
              args:
              - get-token
              - --environment
              - AzurePublicCloud
              - --server-id
              - 6dae42f8-4368-4678-94ff-3960e28e3630
              - --client-id
              - 80faf920-1908-4b52-b5ef-a8e7bedfc67a
              - --tenant-id
              - 3f8a2c1e-5b7d-4e9f-a1c2-d3e4f5a6b7c8
              - --login
              - devicecode
              command: kubelogin
              env: null
              installHint: |2

                kubelogin is not installed which is required to connect to AAD enabled cluster.

                To learn more, please go to https://aka.ms/aks/kubelogin
              provideClusterInfo: false
    """.trimIndent()

    /** int128/kubelogin (`kubectl oidc-login setup`) against Dex, with a client secret and extra scopes. */
    val KUBELOGIN = """
        apiVersion: v1
        kind: Config
        clusters:
        - name: platform
          cluster:
            server: https://k8s.platform.example.org
            certificate-authority-data: ${Pem.certificate("platform-ca")}
        contexts:
        - name: oidc@platform
          context:
            cluster: platform
            namespace: team-a
            user: oidc
        current-context: oidc@platform
        users:
        - name: oidc
          user:
            exec:
              apiVersion: client.authentication.k8s.io/v1beta1
              command: kubectl
              args:
              - oidc-login
              - get-token
              - --oidc-issuer-url=https://dex.example.org
              - --oidc-client-id=kubernetes
              - --oidc-client-secret=ZXhhbXBsZS1hcHAtc2VjcmV0
              - --oidc-extra-scope=email
              - --oidc-extra-scope=groups
              env: null
              interactiveMode: IfAvailable
              provideClusterInfo: false
    """.trimIndent()

    /** A file from before kubectl 1.26 with the removed `auth-provider: oidc`, carrying live-looking tokens. */
    val LEGACY_OIDC = """
        apiVersion: v1
        kind: Config
        clusters:
        - name: legacy
          cluster:
            server: https://legacy.k8s.example.com:6443
            certificate-authority-data: ${Pem.certificate("legacy-ca")}
        contexts:
        - name: alice@legacy
          context:
            cluster: legacy
            user: alice
        current-context: alice@legacy
        users:
        - name: alice
          user:
            auth-provider:
              name: oidc
              config:
                client-id: kubernetes
                client-secret: 1db158f6-177d-4d9c-8a8b-d36869918ec5
                extra-scopes: groups,email
                id-token: ${Pem.jwt("alice")}
                idp-certificate-authority-data: ${Pem.certificate("keycloak-ca")}
                idp-issuer-url: https://keycloak.example.com/realms/k8s
                refresh-token: ${Pem.jwt("alice-refresh")}
    """.trimIndent()
}
