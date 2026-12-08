# CNB 镜像说明

把本仓库的代码与发布物镜像到 [CNB](https://cnb.cool/AndroidDataBackupRestic/Android-DataBackup-Restic)。
落地实现：`.github/workflows/cnb-mirror.yml`。

> 本文里所有接口都用真实令牌跑通过，不是照文档抄的。CNB 的 OpenAPI 规范在
> `https://api.cnb.cool/swagger.json`（Swagger 2.0，203 条路径），字段以它为准。

## 一、一次性准备

在 GitHub 仓库 `Settings → Secrets and variables → Actions` 新增：

| Secret | 值 | 说明 |
| --- | --- | --- |
| `CNB_TOKEN` | CNB 访问令牌 | 需具备 `repo-code:rw` + `repo-release:rw` |

令牌在 CNB 的 `个人设置 → 访问令牌` 创建。**不要**把它写进任何会提交的文件。

首次镜像必须手动跑一次（要推 307 MiB 历史与 249 个 tag）：

```
Actions → Mirror to CNB → Run workflow
  mirror_branches = true
  mirror_tags     = true
  mirror_release  = false      # 首次先别拉 APK，几百 MB
```

之后 `push` 到 `rustic-jni` / `s3`、推 `v*` tag 都会自动镜像。

**Release 不会自动触发，必须靠 build-jni 显式 dispatch。** 原因见下节。

## 一·五、为什么 Release 要显式 dispatch

`on: release: published` 在这条链路上**永远不会触发**。

GitHub 官方规则（[Triggering a workflow](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow#triggering-a-workflow-from-a-workflow)）：

> When you use the repository's `GITHUB_TOKEN` to perform tasks, events triggered by
> the `GITHUB_TOKEN` will not create a new workflow run, with the following exceptions:
> `workflow_dispatch` and `repository_dispatch` events always create workflow runs.

`.github/workflows/build-jni.yaml` 的 Release 是 `softprops/action-gh-release` 配
`secrets.GITHUB_TOKEN` 创建的，属于「GITHUB_TOKEN 产生的事件」，所以：

- `release: published` 不会触发 `cnb-mirror.yml`
- 新建 tag 引起的 `push: tags` **同样不会触发**（tag 也是 GITHUB_TOKEN 打的）

结果是每次构建完都得手动点一次同步。现在 `build-jni.yaml` 末尾加了
**`Trigger CNB mirror`** 步骤，Release 创建成功后主动调：

```bash
gh workflow run cnb-mirror.yml --ref <branch> \
  -f mirror_branches=false \
  -f mirror_tags=true \
  -f mirror_release=true \
  -f release_tag=v<name>.<code> \
  -f asset_scope=all
```

要点：

- **`mirror_tags` 必须为 true**。CNB 建 Release 要求 tag 已在 CNB 仓库里，否则
  报 `target_commitish` / 404；而该 tag 同样是 GITHUB_TOKEN 打的，不会走 `push` 链路。
  `mirror` job 先 force push tag，`release` job 通过 `needs: mirror` 保证顺序。
- `mirror_branches=false`：代码同步由 push 链路负责，这里不重复推 307 MiB 历史。
- `asset_scope=all`：让 CNB 上的 8 个 APK 与 GitHub 完全一致。只想要 arm64 可在
  运行 Build (JNI) 时把 `cnb_asset_scope` 改成 `arm64`。
- `actions: write` 权限：Build (JNI) 的 job 需要它才能 dispatch 另一个 workflow。
- 想临时不镜像，跑 Build (JNI) 时把 `cnb_mirror` 设为 false。

注意 `gh workflow run` 用的是 `--ref <构建分支>`，所以 dispatch 时读的
`cnb-mirror.yml` 是该分支上的版本；本仓库默认分支就是 `rustic-jni`，与发布分支一致。

## 二、分支映射（重要）

| GitHub | CNB | 说明 |
| --- | --- | --- |
| `rustic-jni`（GitHub 默认分支） | `rustic-jni`（CNB 默认分支） | 同名直映，不做任何改名 |
| `s3` | `s3` | 另一条主线 |

两侧完全一致：只有 `rustic-jni` 与 `s3`，**都没有 `main`**。

GitHub 侧默认分支是 `rustic-jni`（`git ls-remote --symref origin HEAD` 返回
`ref: refs/heads/rustic-jni HEAD`）。注意本地 `git branch -r` 里
`origin/HEAD -> origin/s3` 是陈旧的 remote-tracking 缓存，**不要**据此判断。

### 曾经的 main 与它为何被删掉

最初 CNB 仓库的默认分支是 `main`，且当时判断「平台锁定不可改」，所以 workflow
里额外有一条 `mirror_branch rustic-jni main`，把 `rustic-jni` 同时写成 CNB 的
`main`。为了与 GitHub 保持一致，用户在 CNB 网页删掉了 `main`，**默认分支随即
自动落到 `rustic-jni`**——所谓锁定并不成立。因此：

- workflow 已删除写 `main` 的那一行，否则每次 push 都会把 `main` 重新建出来
- 历史上被重建的 `main` 已用 `DELETE /-/git/branches/main` 清掉（实测 HTTP 200）
- 当前 `git ls-remote --symref HEAD` = `ref: refs/heads/rustic-jni HEAD`，
  分支列表只有 `rustic-jni` / `s3`

如果以后要改默认分支，直接在 CNB 网页删掉旧的默认分支即可，无需改 workflow。

## 首次镜像实测

已在开发机本地跑通（workflow 里的逻辑与之等价），供判断耗时：

| 步骤 | 结果 |
| --- | --- |
| 推 2 个分支（rustic-jni / s3） | exit 0 |
| 推 249 个 tag + 307 MiB 历史 | exit 0，**54 秒** |
| CNB 侧核对 | 249 个 tag 与本地集合**逐一相同**，无差异 |

也就是说首次 bootstrap 已经完成，之后 CI 只需要增量推送。

## 三、实测接口清单

仓库 slug：`AndroidDataBackupRestic/Android-DataBackup-Restic`
API base：`https://api.cnb.cool/<slug>`

所有 API 请求都要带：

```
-H "Authorization: Bearer $CNB_TOKEN"
-H "Accept: application/vnd.cnb.api+json"
```

| 动作 | 接口 | 实测结果 |
| --- | --- | --- |
| 列分支 / 删分支 | `GET` / `DELETE/-/git/branches/{name}` | 204，默认分支拒删 |
| 列 tag / 删 tag | `GET` / `DELETE /-/git/tags/{name}` | 204 |
| 建 tag | `POST /-/git/tags` | 201，body 是 `{"name","target"}` |
| 列 Release | `GET /-/releases?page=&page_size=` | 200 |
| 按 tag 查 Release | `GET /-/releases/tags/{tag}` | 200 / 404 |
| 建 Release | `POST /-/releases` | 201 |
| 改 Release | `PATCH /-/releases/{id}` | 200 |
| 删 Release | `DELETE /-/releases/{id}` | 204 |
| 取附件上传地址 | `POST /-/releases/{id}/asset-upload-url` | 201 |
| 确认上传 | `POST /-/releases/{id}/asset-upload-confirmation/{token}/{path}` | 200 |
| 删附件 | `DELETE /-/releases/{id}/assets/{asset_id}` | — |

### 建 Release 的 body

```json
{
  "tag_name": "v3.0.1-Rustic-JNI.30317",
  "target_commitish": "v3.0.1-Rustic-JNI.30317",
  "name": "v3.0.1-Rustic-JNI (Build 30317)",
  "body": "...",
  "draft": false,
  "prerelease": false,
  "make_latest": "true"
}
```

两个类型陷阱（都实测撞过）：

- `make_latest` 是 **字符串** `"true"`，传布尔会
  `400 json: cannot unmarshal bool into Go struct field .make_latest of type string`。
  `draft` / `prerelease` 才是布尔。
- `target_commitish` **必填**，只给 `tag_name` 会 `400 target_commitish is required`。

若 `target_commitish` 指向一个 CNB 上还不存在的 tag，建 Release 会**自动创建该 tag**
（返回里 `target_type: "tag"`）。workflow 里 `release` job 仍然 `needs: mirror`，
是为了保证代码与分支先落地，而不是接口强制。

Release 对象返回的 `id` 是**字符串**（如 `"2127297619972087808"`），拼 URL 直接用即可。
`assets` 在「刚创建」时是 `null`，在列表里是 `[]` —— 迭代时务必写 `(.assets // [])[]`。

## 四、附件上传是三步（最容易踩的地方）

`POST /-/releases/{id}/assets` 这个 GitHub 风格的路径**在 CNB 上不存在**，会 404。

```bash
# ① 申请预签名地址
POST /-/releases/{id}/asset-upload-url
{"asset_name":"x.apk","size":123456,"overwrite":true,"ttl":0}
→ 201 {"upload_url":"https://asset.cnb.cool/assets/t/...",
       "verify_url":"https://api.cnb.cool/.../asset-upload-confirmation/...",
       "expires_in_sec":43200}

# ② 直传（无需鉴权）
PUT <upload_url>   文件体

# ③ 确认（需要鉴权）
POST <verify_url>
```

确认之后 `GET /-/releases/tags/{tag}` 的 `assets[]` 才会出现该文件（带 `sha256`、`size`、下载地址）。
`expires_in_sec` 是 12 小时。

## 五、必须记住的坑

1. **默认分支删掉后会自动落到剩下的某个分支，并非不可改。**
   早期判断是「默认分支 = 空仓库第一次 push 的分支，且没有任何 API 能改」，
   实测不成立：本仓库在 CNB 网页删掉 `main` 之后，默认分支自动变成 `rustic-jni`
   （`git ls-remote --symref HEAD` 返回 `ref: refs/heads/rustic-jni HEAD`）。
   所以不存在「永久锁死」，也不需要在 workflow 里额外维护一个 `main` 别名。
   补充：`/{slug}/-/settings` 是**组织级**接口，用仓库级令牌访问会返回
   `errcode 10023 The token's authorization scope does not match this request`，
   判断默认分支请用 `git ls-remote --symref`，不要指望这个接口。
2. **删 Release 不会连带删 tag。** 删完 `releases` 变 `[]`，tag 仍在。滚动清理只删 Release，
   tag 故意保留（tag 是代码版本标记）。
3. **建 tag 的字段是 `{"name","target"}`**，传 `tag_name`/`ref` 会报
   `parameter name must be positive`。
4. **API 匿名一律 401**（即使仓库是 Public），但 `git ls-remote` / clone 匿名可读、网页 200。
   所以 Release 附件下载需要令牌，`GET /-/releases/download/{tag}/{file}` 无令牌 → 401。
5. **`git push --force` 是刻意的**：CNB 侧是只读副本，源仓库永远权威。历史被改写时也能自愈。
6. 大 push 要 `http.version=HTTP/1.1` + 大 `postBuffer`，否则 307 MiB 首次镜像容易中断。
7. **`GET /-/git/tags` 默认分页只返回 30 条**（本仓库有 249 个 tag）。要全量核对请用
   `git ls-remote --tags`，或自己翻页。`GET /-/releases` 则接受 `page` / `page_size`。
8. **Release 的 `name` / `body` 不要走 `$GITHUB_ENV`**：它们含换行或 `=` 时会把
   env 文件写坏（`=` 之后被截断、换行直接报错）。workflow 里改用
   `jq -j ... > name.txt / body.md` 落文件，再用 `jq --rawfile` 读回 payload；
   用 `-j` 而不是 `-r`，避免多出一个尾部换行。`draft` / `prerelease` 是布尔，
   用 `--argjson` 传 `true|false` 字面量。

## 六、Release 附件的体积现实

单个 GitHub Release 有 **8 个 APK**（arm64-v8a / armeabi-v7a / x86 / x86_64 × foss / premium），
合计约 **467 MB**。历史上有 39 个 Release，全量是 17.6 GB —— 所以：

- 默认 `asset_scope=arm64`，只镜像 `arm64-v8a` 的两个 APK（约 107 MB）
- 需要全量时手动 dispatch 并选 `all`
- `CNB_KEEP_RELEASES=3`，只保留最近 3 个 Release（约 320 MB）

历史 Release 不会自动回填，从下一次发布开始累积。

## 七、排障

| 现象 | 原因 |
| --- | --- |
| `missing secret CNB_TOKEN` | 没配 secret |
| 建 Release 400 `target_commitish is required` | body 少了该字段 |
| 建 Release 400/404 | tag 还没推到 CNB，`mirror` job 失败或未跑 |
| 附件 404 | 用错了 `/-/releases/{id}/assets` 路径，改用三步流程 |
| `reject to delete default branch rustic-jni` | 正常，删当前默认分支会被拒；先把另一个分支设为默认再删，或直接在网页改默认分支 |

## 八、令牌轮换

`CNB_TOKEN` 曾以明文形式出现在调试记录里。上线后建议在 CNB 侧重新生成一次，
只更新 GitHub Secret，workflow 不需要改。