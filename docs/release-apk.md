# 在 GitHub 上出 APK

`.github/workflows/release-apk.yml` 在 GitHub Actions 上打签名 APK，不用本地编译。

| 触发方式 | 结果 |
| --- | --- |
| 合并到 master | 更新预发布 `latest-master`，文件名固定为 `work-master.apk` |
| 推送 `v` 开头的 tag（如 `v3.3.3-1`） | 发正式 Release，附 APK 和 mapping |
| 手动运行并填 tag | 同上，在所选分支的最新提交上打 tag |
| 手动运行不填 tag | master 上同「合并到 master」；其他分支只上传 Actions 构件 |
| 改到出包相关文件的 PR | 用一次性密钥试打包，只验证，不发布 |

## 一次性配置：签名密钥

APK 必须用同一把密钥签名才能覆盖安装。**如果手机上装的是本地用某把密钥打的包，就用那把密钥**
（本地 `local.properties` 里的 `storeFile` 就是它），否则换密钥后第一次安装要先卸载旧版（会清空数据，先备份）。

没有现成密钥时新建一把（PKCS12 格式的密钥密码和库密码是同一个）：

```bash
keytool -genkeypair -v -keystore ~/work-release.jks -storetype PKCS12 \
  -alias work -keyalg RSA -keysize 4096 -validity 36500
```

把密钥写进仓库 Secrets（需要已登录的 `gh`，密码按提示输入，不会留在 shell 历史里）：

```bash
REPO=yeuers-a11y/rikkahub
base64 -i ~/work-release.jks | gh secret set KEYSTORE_BASE64 -R $REPO
gh secret set KEYSTORE_PASSWORD -R $REPO   # 库密码
gh secret set KEY_ALIAS -R $REPO           # 别名，上面例子是 work
gh secret set KEY_PASSWORD -R $REPO        # 密钥密码；PKCS12 时与库密码相同
```

也可以在网页上加：仓库 Settings → Secrets and variables → Actions → New repository secret。

可选：`GOOGLE_SERVICES_JSON` 填 Firebase 控制台下载的 `google-services.json` 全文
（`gh secret set GOOGLE_SERVICES_JSON -R $REPO < google-services.json`）。不配时用占位配置，
App 正常使用，只是 Firebase 统计和崩溃上报不生效。

密钥文件和密码自己备份好，丢了以后就不能覆盖升级。不要把它们提交到仓库。

## 日常用法

```bash
# 下载 master 最新包
gh release download latest-master -R yeuers-a11y/rikkahub -p 'work-master.apk' --clobber

# 发一个正式版本（二选一）
gh workflow run release-apk.yml -R yeuers-a11y/rikkahub -f tag=v3.3.3-1
git tag v3.3.3-1 && git push origin v3.3.3-1

# 看进度
gh run watch -R yeuers-a11y/rikkahub
```

每次构建的 Summary 里会打印签名证书 SHA-256，可以用来确认是不是同一把密钥。
