package io.github.johnnycube.kubekmp.config.golden

/** One golden: a kubeconfig and the expected [GoldenRenderer] output for it. */
internal class Golden(val name: String, val kubeconfig: String, val expected: String) {
    override fun toString(): String = name
}

/**
 * The expected output per distribution (M1-8). Review a change here as carefully as a change to the import itself:
 * every line is a decision the review screen shows to the user.
 */
internal object Goldens {
    val K3S: Golden = Golden(
        "k3s",
        Kubeconfigs.K3S,
        """
        current-context: default
        cluster default
          server: https://127.0.0.1:6443
          certificate-authority-data: present
        user default
          client-certificate-data: present
          client-key-data: secret
          plan: ClientCertificate
            certificate: -----BEGIN CERTIFICATE-----
            key: -----BEGIN EC PRIVATE KEY-----
        context default (current)
          cluster: default
          user: default
          server: https://127.0.0.1:6443, base path: ""
          origin: ServerOrigin(https://127.0.0.1:6443, ca=unknown)
          tls: CUSTOM_CA
          auth: CLIENT_CERTIFICATE
          status: READY
        """.trimIndent() + "\n",
    )

    val K3D: Golden = Golden(
        "k3d",
        Kubeconfigs.K3D,
        """
        current-context: k3d-dev
        cluster k3d-dev
          server: https://0.0.0.0:41245
          certificate-authority-data: present
        user admin@k3d-dev
          client-certificate-data: present
          client-key-data: secret
          plan: ClientCertificate
            certificate: -----BEGIN CERTIFICATE-----
            key: -----BEGIN EC PRIVATE KEY-----
        context k3d-dev (current)
          cluster: k3d-dev
          user: admin@k3d-dev
          server: https://0.0.0.0:41245, base path: ""
          origin: ServerOrigin(https://0.0.0.0:41245, ca=unknown)
          tls: CUSTOM_CA
          auth: CLIENT_CERTIFICATE
          status: READY
        """.trimIndent() + "\n",
    )

    val TALOS: Golden = Golden(
        "talos",
        Kubeconfigs.TALOS,
        """
        current-context: admin@homelab
        cluster homelab
          server: https://192.0.2.50:6443
          certificate-authority-data: present
        user admin@homelab
          client-certificate-data: present
          client-key-data: secret
          plan: ClientCertificate
            certificate: -----BEGIN CERTIFICATE-----
            key: -----BEGIN PRIVATE KEY-----
        context admin@homelab (current)
          cluster: homelab
          user: admin@homelab
          namespace: default
          server: https://192.0.2.50:6443, base path: ""
          origin: ServerOrigin(https://192.0.2.50:6443, ca=unknown)
          tls: CUSTOM_CA
          auth: CLIENT_CERTIFICATE
          status: READY
        """.trimIndent() + "\n",
    )

    val KUBEADM: Golden = Golden(
        "kubeadm",
        Kubeconfigs.KUBEADM,
        """
        current-context: kubernetes-admin@kubernetes
        cluster kubernetes
          server: https://k8s-api.corp.example.com:6443
          certificate-authority-data: present
        user kubernetes-admin
          client-certificate-data: present
          client-key-data: secret
          plan: ClientCertificate
            certificate: -----BEGIN CERTIFICATE-----
            key: -----BEGIN RSA PRIVATE KEY-----
        context kubernetes-admin@kubernetes (current)
          cluster: kubernetes
          user: kubernetes-admin
          server: https://k8s-api.corp.example.com:6443, base path: ""
          origin: ServerOrigin(https://k8s-api.corp.example.com:6443, ca=unknown)
          tls: CUSTOM_CA
          auth: CLIENT_CERTIFICATE
          status: READY
        """.trimIndent() + "\n",
    )

    val EKS: Golden = Golden(
        "eks",
        Kubeconfigs.EKS,
        """
        current-context: arn:aws:eks:eu-central-1:123456789012:cluster/prod
        cluster arn:aws:eks:eu-central-1:123456789012:cluster/prod
          server: https://0123456789ABCDEF0123456789ABCDEF.gr7.eu-central-1.eks.amazonaws.com
          certificate-authority-data: present
        user arn:aws:eks:eu-central-1:123456789012:cluster/prod
          exec: aws (client.authentication.k8s.io/v1beta1)
            arg: --region
            arg: eu-central-1
            arg: eks
            arg: get-token
            arg: --cluster-name
            arg: prod
            arg: --output
            arg: json
            arg: --role-arn
            arg: arn:aws:iam::123456789012:role/eks-admin
            env: AWS_PROFILE=secret
          plan: UnsupportedUntilCloudLogin
            cloud: EKS
            cluster-name: prod
            region: eu-central-1
            role-arn: arn:aws:iam::123456789012:role/eks-admin
            profile: platform-admin
        context arn:aws:eks:eu-central-1:123456789012:cluster/prod (current)
          cluster: arn:aws:eks:eu-central-1:123456789012:cluster/prod
          user: arn:aws:eks:eu-central-1:123456789012:cluster/prod
          server: https://0123456789abcdef0123456789abcdef.gr7.eu-central-1.eks.amazonaws.com, base path: ""
          origin: ServerOrigin(https://0123456789abcdef0123456789abcdef.gr7.eu-central-1.eks.amazonaws.com, ca=unknown)
          tls: CUSTOM_CA
          auth: CLOUD_LOGIN
          status: NEEDS_INPUT
          finding: CLOUD_LOGIN_REQUIRED (NEEDS_INPUT) at user
        """.trimIndent() + "\n",
    )

    val GKE: Golden = Golden(
        "gke",
        Kubeconfigs.GKE,
        """
        current-context: gke_acme-prod_europe-west3_prod
        cluster gke_acme-prod_europe-west3_prod
          server: https://203.0.113.7
          certificate-authority-data: present
        user gke_acme-prod_europe-west3_prod
          exec: gke-gcloud-auth-plugin (client.authentication.k8s.io/v1beta1)
          plan: UnsupportedUntilCloudLogin
            cloud: GKE
        context gke_acme-prod_europe-west3_prod (current)
          cluster: gke_acme-prod_europe-west3_prod
          user: gke_acme-prod_europe-west3_prod
          server: https://203.0.113.7, base path: ""
          origin: ServerOrigin(https://203.0.113.7, ca=unknown)
          tls: CUSTOM_CA
          auth: CLOUD_LOGIN
          status: NEEDS_INPUT
          finding: CLOUD_LOGIN_REQUIRED (NEEDS_INPUT) at user
        """.trimIndent() + "\n",
    )

    val AKS: Golden = Golden(
        "aks",
        Kubeconfigs.AKS,
        """
        current-context: aks-prod
        cluster aks-prod
          server: https://aks-prod-dns-1a2b3c4d.hcp.westeurope.azmk8s.io:443
          certificate-authority-data: present
        user clusterUser_rg-prod_aks-prod
          exec: kubelogin (client.authentication.k8s.io/v1beta1)
            arg: get-token
            arg: --environment
            arg: AzurePublicCloud
            arg: --server-id
            arg: 6dae42f8-4368-4678-94ff-3960e28e3630
            arg: --client-id
            arg: 80faf920-1908-4b52-b5ef-a8e7bedfc67a
            arg: --tenant-id
            arg: 3f8a2c1e-5b7d-4e9f-a1c2-d3e4f5a6b7c8
            arg: --login
            arg: devicecode
          plan: UnsupportedUntilCloudLogin
            cloud: AKS
            server-id: 6dae42f8-4368-4678-94ff-3960e28e3630
            client-id: 80faf920-1908-4b52-b5ef-a8e7bedfc67a
            tenant-id: 3f8a2c1e-5b7d-4e9f-a1c2-d3e4f5a6b7c8
            environment: PUBLIC
        context aks-prod (current)
          cluster: aks-prod
          user: clusterUser_rg-prod_aks-prod
          server: https://aks-prod-dns-1a2b3c4d.hcp.westeurope.azmk8s.io, base path: ""
          origin: ServerOrigin(https://aks-prod-dns-1a2b3c4d.hcp.westeurope.azmk8s.io, ca=unknown)
          tls: CUSTOM_CA
          auth: CLOUD_LOGIN
          status: NEEDS_INPUT
          finding: CLOUD_LOGIN_REQUIRED (NEEDS_INPUT) at user
        """.trimIndent() + "\n",
    )

    val KUBELOGIN: Golden = Golden(
        "kubelogin",
        Kubeconfigs.KUBELOGIN,
        """
        current-context: oidc@platform
        cluster platform
          server: https://k8s.platform.example.org
          certificate-authority-data: present
        user oidc
          exec: kubectl (client.authentication.k8s.io/v1beta1)
            arg: oidc-login
            arg: get-token
            arg: --oidc-issuer-url=https://dex.example.org
            arg: --oidc-client-id=kubernetes
            arg: --oidc-client-secret=ZXhhbXBsZS1hcHAtc2VjcmV0
            arg: --oidc-extra-scope=email
            arg: --oidc-extra-scope=groups
          plan: Oidc
            issuer: https://dex.example.org
            client-id: kubernetes
            client-secret: secret
            extra-scopes: [email, groups]
        context oidc@platform (current)
          cluster: platform
          user: oidc
          namespace: team-a
          server: https://k8s.platform.example.org, base path: ""
          origin: ServerOrigin(https://k8s.platform.example.org, ca=unknown)
          tls: CUSTOM_CA
          auth: OIDC, issuer host dex.example.org
          status: READY
        """.trimIndent() + "\n",
    )

    val LEGACY_OIDC: Golden = Golden(
        "legacy-oidc",
        Kubeconfigs.LEGACY_OIDC,
        """
        current-context: alice@legacy
        cluster legacy
          server: https://legacy.k8s.example.com:6443
          certificate-authority-data: present
        user alice
          auth-provider: oidc
            config: client-id
            config: client-secret
            config: extra-scopes
            config: id-token
            config: idp-certificate-authority-data
            config: idp-issuer-url
            config: refresh-token
          plan: ImportedOidcSession
            id-token: secret
            refresh-token: secret
            session: Oidc
              issuer: https://keycloak.example.com/realms/k8s
              client-id: kubernetes
              client-secret: secret
              extra-scopes: [groups, email]
        context alice@legacy (current)
          cluster: legacy
          user: alice
          server: https://legacy.k8s.example.com:6443, base path: ""
          origin: ServerOrigin(https://legacy.k8s.example.com:6443, ca=unknown)
          tls: CUSTOM_CA
          auth: IMPORTED_OIDC_SESSION, issuer host keycloak.example.com
          status: READY
          finding: IMPORTED_SESSION_UNVERIFIED (WARNING) at user.auth-provider
        """.trimIndent() + "\n",
    )

    val ALL: List<Golden> = listOf(K3S, K3D, TALOS, KUBEADM, EKS, GKE, AKS, KUBELOGIN, LEGACY_OIDC)
}
