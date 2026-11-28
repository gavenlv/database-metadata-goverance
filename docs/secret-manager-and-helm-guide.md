# 深入解析：Secret Manager 凭据加载 与 Helm Chart

> 面向第一次接触 Kubernetes / GCP / Helm 的读者。读完你应该能回答三个问题：
>
> 1. ClickHouse 密码存在哪里，应用是怎么读到“最新”密码的？
> 2. 改密码之后，为什么不用重启 Pod，多久会生效？
> 3. `helm/clickhouse-metrics` 里的每个文件是干什么的，`helm install` 之后集群里到底多了哪些东西？

---

## 0. 先认识三个角色

| 角色 | 是什么 | 在本项目中的职责 |
| --- | --- | --- |
| **Google Secret Manager** | GCP 的托管密钥仓库，支持版本化 | 保存 ClickHouse 凭据 JSON，永远有一个 `latest` 版本 |
| **External Secrets Operator（ESO）** | 跑在 K8s 里的控制器 | 定期从 Secret Manager 拉取内容，写成 Kubernetes Secret |
| **Kubernetes Secret + Volume** | K8s 原生的密钥对象与挂载机制 | 把 Secret 以文件形式放进 Pod 的 `/etc/clickhouse-credentials/` |

一句话总结整条链路：

```
Secret Manager →(ESO 定时拉取)→ Kubernetes Secret →(kubelet 挂载)→ Pod 内文件 →(应用定时重读)→ ClickHouse 查询
```

> 密码从头到尾**不会出现在镜像、Chart 或 Git 仓库里**，只存在 Secret Manager 和集群内的 Secret 对象中。

---

## 1. 全局架构

```mermaid
flowchart LR
    SM[("Google Secret Manager<br/>clickhouse-credentials-prod")]
    ESO["External Secrets Operator<br/>（external-secrets 命名空间）"]
    SEC[("Kubernetes Secret<br/>clickhouse-metrics-credentials")]
    POD["应用 Pod<br/>clickhouse-metrics"]
    FILE["挂载文件<br/>/etc/clickhouse-credentials/credentials.json"]
    CH[("ClickHouse 节点<br/>clickhouse1..4:8123")]

    SM -->|"读取 latest 版本"| ESO
    ESO -->|"refreshInterval 30s~1m"| SEC
    SEC -->|"kubelet 同步"| FILE
    FILE -->|"credentialsRefresh 10~15s"| POD
    POD -->|"HTTP + X-ClickHouse-User/Key"| CH
```

对应到具体资源：

| 层 | 资源 | 由谁创建 |
| --- | --- | --- |
| GCP | Secret `clickhouse-credentials-prod` | 运维用 `gcloud` 手动创建 |
| GCP IAM | GSA `clickhouse-metrics@...` + 绑定 | 运维用 `gcloud` 手动创建 |
| K8s | `ServiceAccount`（带 WI 注解） | Helm Chart |
| K8s | `SecretStore`（gcpsm） | Helm Chart |
| K8s | `ExternalSecret` → `Secret` | Helm Chart / ESO |
| K8s | `ConfigMap`、`Deployment`、`Service`、`Ingress` | Helm Chart |

---

## 2. 凭据是如何被应用读取的

### 2.1 凭据长什么样

Secret Manager 里存的不是单个密码，而是一个 **JSON 对象**，key 是节点名称，必须与 `values-*.yaml` 中 `clickhouse.nodes[].name` 完全一致：

```json
{
  "clickhouse1": { "user": "dashboard", "password": "p@ss-1" },
  "clickhouse2": { "user": "dashboard", "password": "p@ss-2" },
  "clickhouse3": { "user": "dashboard", "password": "p@ss-3" }
}
```

这样一份 Secret 就能覆盖整个集群；新增节点时只需在 JSON 里加一个 key。

### 2.2 完整链路（5 段）

1. **存储**：运维把 JSON 写入 Secret Manager，得到版本号；`latest` 永远指向最新版本。
2. **同步**：ESO 的 `ExternalSecret` 按 `refreshInterval`（dev 1m，staging/prod 30s）访问 Secret Manager，把内容写进同名 Kubernetes Secret。
3. **挂载**：kubelet 把 Secret 以**目录**形式挂载到 Pod 的 `/etc/clickhouse-credentials`，文件名为 `credentials.json`。
4. **读取**：应用启动时不会阻塞等待，第一次查 ClickHouse 时按需读取文件；之后每隔 `credentialsRefresh`（默认 15s，prod 10s）检查一次文件是否变化。
5. **使用**：每个 HTTP 请求发出前，从内存缓存里按节点名取凭据，写入 `X-ClickHouse-User` / `X-ClickHouse-Key` 请求头。

时序图（密码轮换全过程）：

```mermaid
sequenceDiagram
    autonumber
    actor Ops as 运维
    participant SM as Secret Manager
    participant ESO as External Secrets Operator
    participant API as Kubernetes API
    participant Kube as kubelet
    participant App as 应用 Pod
    participant CH as ClickHouse

    Ops->>SM: gcloud secrets versions add（新版本）
    loop 每隔 refreshInterval 30s~1m
        ESO->>SM: 读取 latest 版本
        SM-->>ESO: 返回凭据 JSON
        ESO->>API: 创建/更新 Secret
    end
    Kube->>API: watch 到 Secret 变化
    Kube->>App: 原子替换挂载文件（..data 符号链接切换）
    App->>App: 下次查询时发现本地缓存已过期
    App->>App: 读取文件、解析 JSON、替换内存缓存
    App->>CH: 用新密码发起查询
    CH-->>App: 200 OK
    Note over App,CH: 全程无需重启 Pod
```

### 2.3 应用代码级流程（`ClickHouseCredentials`）

核心类：[ClickHouseCredentials.java](../src/main/java/dev/clickhouse/metrics/clickhouse/ClickHouseCredentials.java)。它遵循“**懒加载 + TTL 缓存 + 内容比对**”三个原则：

```java
public Credential resolve(ClickHouseProperties.Node node) {
    Credential dynamic = credentials().get(node.name());
    if (dynamic == null) {
        return new Credential(node.user(), node.password()); // 回退内联配置
    }
    String user = dynamic.user() == null || dynamic.user().isBlank() ? node.user() : dynamic.user();
    String password = dynamic.password() == null ? node.password() : dynamic.password();
    return new Credential(user, password);
}

private Map<String, Credential> credentials() {
    // 1) 未配置 credentials-file → 直接使用内联凭据
    // 2) 距上次加载 < refreshMillis → 直接返回内存缓存（绝大多数请求走这里）
    // 3) 过期后加锁二次检查，避免并发重复读取
    // 4) 文件不存在 → 清空缓存并回退内联凭据
    // 5) 文件内容与上次相同 → 不重复解析（避免日志噪音）
    // 6) JSON 解析失败 → 保留旧缓存，只记录 WARN
}
```

决策流程图：

```mermaid
flowchart TD
    A["ClickHouseClient.query()"] --> B["credentials.resolve(node)"]
    B --> C{"配置了 credentials-file 吗？"}
    C -- "否" --> D["使用 application.yml 内联 user/password"]
    C -- "是" --> E{"距上次加载 < refreshMillis？"}
    E -- "是" --> F["返回内存缓存（常见路径）"]
    E -- "否" --> G["加锁并二次检查"]
    G --> H{"文件存在？"}
    H -- "否" --> I["清空缓存<br/>回退内联凭据"]
    H -- "是" --> J["读取文件全文"]
    J --> K{"内容与上次相同？"}
    K -- "是" --> F
    K -- "否" --> L{"JSON 能解析吗？"}
    L -- "否" --> M["记录 WARN<br/>保留旧缓存"]
    L -- "是" --> N["替换缓存<br/>INFO 记录节点列表"]
    N --> F
```

几个容易忽略的细节：

| 行为 | 原因 |
| --- | --- |
| 读取是**懒加载**，没有独立定时线程 | 只有真正查询时才检查，避免空转；最长滞后就是一个 `refreshMillis` |
| `refreshMillis` 最小 1000ms | 防止配置成 0 导致每个请求都读磁盘 |
| 内容不变就不重新解析 | 减少日志和 JSON 解析开销 |
| 解析失败保留旧缓存 | 一次写坏文件不会让整个监控立刻失去凭据 |
| 文件消失时清空缓存并回退内联 | Pod 启动早期 Secret 还没同步时不至于崩溃 |
| 以节点名匹配，缺失则回退内联 | 可以只把部分节点密码放进 Secret Manager |

### 2.4 时间线：改密码后多久生效

| 步骤 | 触发者 | 间隔 / 耗时 |
| --- | --- | --- |
| 1. 新密码写入 Secret Manager 新版本 | 运维 `gcloud secrets versions add` | 立即 |
| 2. ESO 发现 `latest` 并更新 K8s Secret | `secretManager.refreshInterval` | dev 1 分钟，staging/prod 30 秒 |
| 3. kubelet 把新内容同步到挂载文件 | kubelet 自身同步周期（默认约 1 分钟） | 通常 1–2 分钟内 |
| 4. 应用读取新文件 | 下次查询时检查 `credentialsRefresh` | 最长 15 秒（prod 10 秒） |

**端到端通常 1–3 分钟**，期间旧密码仍可用，不会出现查询中断（前提是 ClickHouse 侧旧密码还没被禁用）。

### 2.5 为什么不用重启：目录挂载 vs `subPath`

Deployment 中凭据卷是**目录挂载**，而不是 `subPath`：

```yaml
volumeMounts:
  - name: credentials
    mountPath: /etc/clickhouse-credentials   # 注意：没有 subPath
    readOnly: true
```

- Kubernetes 更新 Secret 时，会先写一个新的 `..data` 目录，再用**原子符号链接切换**指向它。
- 目录挂载能看到符号链接切换，因此文件内容会更新。
- 如果用 `subPath`，挂载的是文件 inode 的副本，**Secret 更新后容器里仍是旧内容**，必须重启 Pod。这是很多“改了密码不生效”问题的根因。

应用读取的是 `credentials.json`，它本身是一个指向 `..data/credentials.json` 的符号链接；`Files.readString` 会跟随链接，读到最新内容。

### 2.6 失败场景与排查

| 现象 | 可能原因 | 排查方式 |
| --- | --- | --- |
| 节点全部离线，日志有 401/403 | ESO 没同步成功，Pod 用的是空密码 | `kubectl -n clickhouse-metrics get externalsecret` 看 `STATUS` |
| `ExternalSecret` 报 `SecretSyncedError` | GSA 没有 `secretmanager.secretAccessor`，或 KSA↔GSA 绑定错误 | 检查 IAM policy 与 `PROJECT.svc.id.goog[ns/ksa]` 拼写 |
| `SecretStore` 报 `Valid=False` | `gcp.region` / `gcp.clusterName` / `projectId` 填错 | `kubectl describe secretstore` |
| 挂载目录为空 | ExternalSecret 首次同步未完成，Secret 是 `optional: true` | 等待同步，或查看 ESO 日志 |
| 文件有内容但应用仍用旧密码 | 缓存未过期 / kubelet 未刷新 | 等待；`kubectl exec` 进容器 `cat` 文件对比 |
| 日志出现 `Unable to read ... credentials` | JSON 格式错误或权限问题 | 校验 JSON；确认 `fsGroup: 10001` 可读 |
| 应用日志没有 `Loaded credentials for nodes ...` | `credentials-file` 路径不对 | 检查 ConfigMap 中 `clickhouse.credentials-file` |

成功加载时日志类似：

```
Loaded credentials for nodes [clickhouse1, clickhouse2] from /etc/clickhouse-credentials/credentials.json
```

---

## 3. Helm Chart 完全解析

### 3.1 Chart 是什么

Helm 是 Kubernetes 的“包管理器”：

- **Chart** = 模板 + 默认值；
- **values** = 每个环境的参数；
- **Release** = 一次安装实例，有名字和命名空间，可升级/回滚。

`helm template` 可以把模板渲染成普通 YAML 先看效果，`helm install/upgrade` 才真正提交给集群。

### 3.2 文件地图

| 文件 | 作用 |
| --- | --- |
| `Chart.yaml` | Chart 元数据：名称、版本、`appVersion`、最低 K8s 版本 |
| `values.yaml` | **默认值**，所有可配置项的“字典” |
| `values-dev.yaml` / `values-staging.yaml` / `values-prod.yaml` | 各环境覆盖值（副本数、节点、Secret 名、域名、资源） |
| `.helmignore` | 打包时忽略的文件 |
| `templates/_helpers.tpl` | 命名与标签模板：`fullname`、`selectorLabels`、KSA 名、Secret 名 |
| `templates/serviceaccount.yaml` | 创建 KSA，写入 Workload Identity 注解 |
| `templates/secretstore.yaml` | 创建 ESO `SecretStore`（gcpsm + Workload Identity） |
| `templates/externalsecret.yaml` | 创建 `ExternalSecret`，把 Secret Manager 同步成 K8s Secret |
| `templates/configmap.yaml` | 渲染 `application.yml`（节点列表、阈值、凭据路径） |
| `templates/deployment.yaml` | 应用 Pod：探针、安全上下文、卷挂载、环境变量 |
| `templates/service.yaml` | 集群内 Service（ClusterIP:80 → 8080） |
| `templates/ingress.yaml` | 可选 Ingress，对外暴露 Dashboard |
| `templates/NOTES.txt` | `helm install` 后打印的提示（访问方式、一次性 GCP 操作） |

### 3.3 值是怎么一层层覆盖的

```
values.yaml（默认）
    └── values-prod.yaml（环境覆盖）
            └── --set image.tag=1.0.0（命令行临时覆盖）
```

优先级从左到右递增。核心配置分区：

| 分区 | 说明 |
| --- | --- |
| `image` | 镜像仓库与 tag |
| `serviceAccount` | 是否创建 KSA，以及 `iam.gke.io/gcp-service-account` 注解 |
| `gcp` | `projectId`、集群 `region`、`clusterName`（给 SecretStore 用） |
| `clickhouse` | 节点列表、超时、采样间隔、历史保留、凭据重读间隔 |
| `anomaly` | 异常窗口与各规则阈值 |
| `secretManager` | Secret 名称、同步间隔、挂载路径、是否创建 SecretStore |
| `service` / `ingress` | 网络暴露方式 |
| `resources` | CPU/内存 requests 与 limits |

### 3.4 渲染出的资源全景

```mermaid
flowchart TD
    V["values-<env>.yaml"] --> H["helm template / install"]
    H --> CM["ConfigMap<br/>application.yml"]
    H --> SA["ServiceAccount<br/>+ Workload Identity 注解"]
    H --> SS["SecretStore<br/>gcpsm workloadIdentity"]
    H --> ES["ExternalSecret<br/>version: latest"]
    H --> DP["Deployment<br/>Pod: clickhouse-metrics"]
    H --> SV["Service<br/>ClusterIP :80"]
    H --> IG["Ingress（可选）"]
    H --> NT["NOTES.txt<br/>安装后提示"]

    SS -. "引用" .-> SA
    ES -. "通过" .-> SS
    ES -. "生成" .-> KS["Secret<br/>clickhouse-metrics-credentials"]
    DP -. "挂载" .-> CM
    DP -. "挂载（目录）" .-> KS
    SV --> DP
    IG --> SV
```

### 3.5 命名规则（`_helpers.tpl`）

| 名称 | 规则 | 例子（release=`clickhouse-metrics`，namespace=`clickhouse-metrics`） |
| --- | --- | --- |
| `fullname` | release 名已包含 chart 名则直接用 release 名 | `clickhouse-metrics` |
| `serviceAccountName` | 默认等于 `fullname` | `clickhouse-metrics` |
| `credentialsSecretName` | `<fullname>-credentials` | `clickhouse-metrics-credentials` |
| `secretStoreName` | `<fullname>-gcp` | `clickhouse-metrics-gcp` |
| 通用标签 | `app.kubernetes.io/name/instance/version`、`environment` | 用于筛选与审计 |

> 如果 release 名不含 chart 名（例如 `helm install ch-metrics`），`fullname` 会变成 `ch-metrics-clickhouse-metrics`，KSA / Secret 名称也随之变化。Workload Identity 绑定里的 KSA 名必须与之匹配。

### 3.6 Deployment 逐项解释

| 配置 | 值 | 为什么 |
| --- | --- | --- |
| `replicas` | dev 1，staging/prod 2 | 多副本提高可用性 |
| `serviceAccountName` | `fullname` | 让 Pod 使用带 WI 注解的 KSA |
| `securityContext.runAsNonRoot` | `true`，UID/GID 10001 | 不使用 root |
| `readOnlyRootFilesystem` | `true` | 防止运行时写入镜像层 |
| `capabilities.drop` | `ALL` | 最小能力集 |
| `env.SPRING_CONFIG_ADDITIONAL_LOCATION` | `/etc/clickhouse-metrics/` | 让 Spring 额外加载 ConfigMap 里的 `application.yml` |
| `env.JAVA_TOOL_OPTIONS` | `-XX:MaxRAMPercentage=75` | 按容器内存限额设置 JVM 堆 |
| `livenessProbe` | `GET /api/health`，20s 起、20s 间隔 | 进程假死时重启 |
| `readinessProbe` | `GET /api/health`，10s 起、10s 间隔 | 未就绪时不接流量 |
| `checksum/config` 注解 | ConfigMap 的 hash | **只有静态配置变化**才滚动重启 |
| `credentials` 卷 | `optional: true` | ESO 首次同步完成前也能启动；目录挂载支持热更新 |
| `tmp` 空目录卷 | `/tmp` | 只读根文件系统下仍可写临时文件 |

注意：凭据变化**不会**触发滚动重启，因为它通过文件热加载；只有 ConfigMap（节点地址、阈值等）变化才会触发。

### 3.7 ConfigMap：应用的静态配置

Chart 把值渲染成一份 `application.yml` 挂到 `/etc/clickhouse-metrics/`：

```yaml
clickhouse:
  timeout: 4s
  sample-interval-ms: 3000
  retention-minutes: 30
  credentials-file: /etc/clickhouse-credentials/credentials.json
  credentials-refresh: 10s
  nodes:
    - name: "clickhouse1"
      url: "http://clickhouse1.clickhouse.svc.cluster.local:8123"
      user: "default"
anomaly:
  window-hours: 24
  slow-sql-ms: 60000
  mutation-threshold: 50
```

`credentials-file` 与 `credentials-refresh` 只在 `secretManager.enabled=true` 时渲染。

### 3.8 SecretStore 与 ExternalSecret

**SecretStore**（`templates/secretstore.yaml`）回答“ESO 用什么身份访问 GCP”：

```yaml
spec:
  provider:
    gcpsm:
      projectID: "my-project-prod"
      auth:
        workloadIdentity:
          clusterLocation: "europe-west1"
          clusterName: "gke-clickhouse-prod"
          serviceAccountRef:
            name: clickhouse-metrics    # 应用的 KSA
```

`workloadIdentity` 模式不需要把 GCP 密钥文件放进集群：ESO 为这个 KSA 换取短期 token，再借助 GKE Workload Identity 以 GSA 身份调用 Secret Manager。

**ExternalSecret**（`templates/externalsecret.yaml`）回答“同步什么、同步到哪”：

```yaml
spec:
  refreshInterval: "30s"                   # 多久拉一次
  secretStoreRef:
    name: clickhouse-metrics-gcp
    kind: SecretStore
  target:
    name: clickhouse-metrics-credentials   # 生成/更新的 K8s Secret 名
    creationPolicy: Owner                  # 生命周期跟随 ExternalSecret
  data:
    - secretKey: credentials.json          # Secret 内的 key = 挂载后的文件名
      remoteRef:
        key: clickhouse-credentials-prod   # Secret Manager 的 secret id
        version: latest                    # 永远取最新版本
```

几个容易踩的点：

- `target.name` 必须与 Deployment 里引用的 Secret 名一致（Chart 都用同一个 helper，天然一致）。
- `data.secretKey` 是**挂载后的文件名**，必须与 `clickhouse.credentials-file` 的最后一段相同。
- `version: latest` 是“跟随最新版本”的关键；写死版本号会导致轮换后仍读旧值。
- 当平台已有统一的 `ClusterSecretStore` 时，可设置 `secretManager.createSecretStore=false`，并指定 `secretStoreRef.kind: ClusterSecretStore` 与名称。

### 3.9 Service 与 Ingress

- **Service**：`ClusterIP`，`port 80 → targetPort 8080`，供 Ingress 和集群内访问。
- **Ingress**：`ingress.enabled=true` 时创建，默认 class `gce`，按 `ingress.hosts[]` 配置域名与路径。HTTPS 可另挂 ManagedCertificate 或在 GKE 层用 Gateway。
- 临时访问可以不改 Ingress，直接端口转发：

```bash
kubectl -n clickhouse-metrics port-forward svc/clickhouse-metrics 8080:80
```

### 3.10 安装、升级、回滚

```bash
# 渲染检查（不提交集群）
helm lint ./helm/clickhouse-metrics
helm template clickhouse-metrics ./helm/clickhouse-metrics \
  -f ./helm/clickhouse-metrics/values-prod.yaml

# 安装/升级
helm upgrade --install clickhouse-metrics ./helm/clickhouse-metrics \
  --namespace clickhouse-metrics --create-namespace \
  -f ./helm/clickhouse-metrics/values-prod.yaml \
  --set image.tag=1.0.0

# 查看历史与回滚
helm history clickhouse-metrics -n clickhouse-metrics
helm rollback clickhouse-metrics 1 -n clickhouse-metrics
```

安装后验证：

```bash
kubectl -n clickhouse-metrics get pods,svc,ingress
kubectl -n clickhouse-metrics get secretstore,externalsecret
kubectl -n clickhouse-metrics describe externalsecret clickhouse-metrics-credentials
kubectl -n clickhouse-metrics logs deploy/clickhouse-metrics --tail=100
kubectl -n clickhouse-metrics exec deploy/clickhouse-metrics -- \
  cat /etc/clickhouse-credentials/credentials.json
```

### 3.11 Helm 排障速查

| 现象 | 排查命令 | 常见原因 |
| --- | --- | --- |
| Pod `CreateContainerConfigError` | `kubectl describe pod <pod>` | 引用的 Secret/ConfigMap 不存在 |
| Pod 一直 `Pending` | `kubectl describe pod` | 资源不足、节点选择器/污点不匹配 |
| 探针失败重启 | `kubectl logs --previous` | ClickHouse 不可达导致启动慢，或端口不对 |
| ExternalSecret 不 Ready | `kubectl describe externalsecret` | IAM 权限、WI 绑定、clusterName/region 错误 |
| 改了 values 没生效 | `helm get values`、`helm get manifest` | 没有 `upgrade`，或被 `--set` 覆盖 |
| 改密码后仍用旧值 | 对比容器内文件与 Secret | kubelet 未刷新、用了 `subPath`、ESO 未同步 |

---

## 4. 从零到运行的完整顺序（小白版）

1. **GCP 侧**：开启 `secretmanager.googleapis.com`；创建 Artifact Registry 仓库。
2. **集群侧**：开启 Workload Identity（`--workload-pool=PROJECT.svc.id.goog`）。
3. **创建 GSA**：`clickhouse-metrics@PROJECT.iam.gserviceaccount.com`。
4. **创建 Secret**：`clickhouse-credentials-prod`，内容为按节点名索引的 JSON。
5. **授权**：给 GSA 绑定该 Secret 的 `roles/secretmanager.secretAccessor`。
6. **绑定身份**：GSA 上绑定 `roles/iam.workloadIdentityUser`，member 为 `PROJECT.svc.id.goog[clickhouse-metrics/clickhouse-metrics]`。
7. **装 ESO**：`helm install external-secrets ...`。
8. **打包镜像**：`mvn package` → `docker build` → `docker push`。
9. **装 Chart**：`helm upgrade --install ... -f values-prod.yaml`。
10. **验证**：Pod Running、ExternalSecret `SecretSynced`、日志出现 `Loaded credentials for nodes ...`、Dashboard 节点在线。

---

## 5. 关键词表

| 缩写 | 全称 | 一句话解释 |
| --- | --- | --- |
| GSA | Google Service Account | GCP 里的服务账号，被授予访问 Secret 的权限 |
| KSA | Kubernetes Service Account | Pod 使用的 K8s 身份，通过注解映射到 GSA |
| WI | Workload Identity | GKE 让 KSA 安全模拟 GSA 的机制，无需密钥文件 |
| ESO | External Secrets Operator | 把外部密钥仓库同步成 K8s Secret 的控制器 |
| TTL | Time To Live | 缓存有效期，这里指凭据文件的重读间隔 |
| latest | Secret Manager 版本别名 | 永远指向最新创建的版本 |

---

相关文档：[README](../README.md)（快速开始、API、部署命令）。
