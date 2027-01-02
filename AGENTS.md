# AGENTS.md

本文件为在 `cuiqingbin/clash-flux-android` 仓库中协作的开发者与自动化编码代理提供本地构建、验证命令与工程规范。

## 环境要求

- **JDK**：JDK 21（通过 `JAVA_HOME` 或 `JAVA21_HOME` 指定）
- **Android SDK**：`compileSdk = 36` / `targetSdk = 36`（通过 `ANDROID_HOME` 或 `local.properties` 中的 `sdk.dir` 指定）
- **构建工具**：Gradle 9.9.4（通过仓库内 `./gradlew` Wrapper 执行，AGP 9.0.1）

## 与 CI 一致的本地验证命令

`.github/workflows/ci.yml` 定义了 4 GiB JVM 堆参数：

```bash
CI_GRADLE_JVMARGS="-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8"
```

> 说明：`gradle.properties` 中默认配置为 `-Xmx2048m` 以兼顾轻量本地开发；在本地复现 CI 完整构建或 R8 混淆时，建议显式传入上述 `CI_GRADLE_JVMARGS` 参数。

### 1. 格式检查、Debug 单元测试（含 Robolectric Compose UI 测试）、AndroidTest 编译与 Lint（对应 `ci` 作业）

```bash
./gradlew spotlessCheck testDebugUnitTest compileDebugAndroidTestKotlin lintDebug --continue \
  -Dorg.gradle.jvmargs="-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8"
```

`:app:testDebugUnitTest` 通过 Robolectric（配置见 `app/src/test/resources/robolectric.properties`）在本地 JVM 中同时执行纯 Kotlin 单元测试与 `app/src/sharedTest/java/` 下的全部 Compose UI 测试，无需启动 Android 模拟器或连接真机。

如需单独执行或定向筛选 Compose UI 测试：

```bash
# 运行全部 5 个 Compose UI 测试套件
./gradlew :app:testDebugUnitTest \
  --tests "com.clashflux.android.ui.main.DashboardScreenTest" \
  --tests "com.clashflux.android.ui.main.DashboardTelemetryRecompositionTest" \
  --tests "com.clashflux.android.ui.profiles.ProfileEditorDraftPersistenceTest" \
  --tests "com.clashflux.android.ui.main.ScreenComponentsTest" \
  --tests "com.clashflux.android.ui.main.AccessibilityAndAdaptiveLayoutTest"

# 运行单个测试类或单个测试方法
./gradlew :app:testDebugUnitTest --tests "com.clashflux.android.ui.main.ScreenComponentsTest"
./gradlew :app:testDebugUnitTest --tests "com.clashflux.android.ui.main.DashboardScreenTest.displaysCurrentProfileNodeAndTrafficSummary"
```

如需自动格式化全仓 Kotlin 源码（`app/src/**/*.kt`）与 Gradle Kotlin DSL 脚本（`*.gradle.kts`、`app/*.gradle.kts`）：

```bash
./gradlew spotlessApply
```

产物报告路径：
- 单元测试报告（含 Compose UI 测试）：`app/build/reports/tests/testDebugUnitTest/`
- Android Lint 报告：`app/build/reports/lint-results-debug.html`

#### 测试源集分层约定
- `app/src/test/java/`：纯 JVM 单元测试（不依赖 Android UI 渲染）。
- `app/src/sharedTest/java/`：纯 Jetpack Compose UI 测试（仅依赖 `createComposeRule()`、Compose 语义树与基础资源加载，不调用原生 JNI 或 `VpnService`）。该目录同时挂载到 `test` 与 `androidTest` 源集，测试类需标注 `@RunWith(AndroidJUnit4::class)`，以便在 JVM（Robolectric）与真机/模拟器中共享同一套源码。
- `app/src/androidTest/java/`：依赖真实 JNI（`libbridge.so`、`libclash.so`）或 `VpnService` 系统能力的真机集成测试。

### 2. Release/R8 冒烟构建与关键 Lint（对应 `release-smoke` 作业）

```bash
./gradlew :app:assembleRelease :app:lintVitalRelease \
  -Dorg.gradle.jvmargs="-Xmx4096m -XX:MaxMetaspaceSize=1024m -Dfile.encoding=UTF-8"
```

产物报告路径：
- Release 关键 Lint 报告：`app/build/reports/lint-results-release*.html`（当 `:app:lintVitalRelease` 未检出致命问题时，AGP 可能不生成 HTML 报告，工作流已配置 `if-no-files-found: ignore`）

> 说明：在未设置 `RELEASE_REQUIRE_SIGNING=true` 且未配置正式签名凭据时，`app/build.gradle.kts` 会自动回退至 Debug 签名完成 R8 全模式混淆、资源压缩与 `lintVitalRelease` 验证，无需发布密钥。

### 3. `release-smoke` 高风险触发路径

在 `main` 分支 `push` 时 `release-smoke` 无条件运行；在 `pull_request` 中修改以下任意路径时自动触发：
- 构建与混淆配置：`app/proguard-rules.pro`、`app/build.gradle.kts`、`build.gradle.kts`、`settings.gradle.kts`、`gradle.properties`
- 依赖与工具链：`gradle/libs.versions.toml`、`gradle/wrapper/**`
- JNI 与序列化保留范围：`app/src/main/java/com/github/kr328/clash/core/**`、`app/src/main/java/com/clashflux/android/model/**`、`app/src/main/java/com/clashflux/android/core/**`、`app/src/main/jniLibs/**`
- 清单、资源与工作流：`app/src/main/AndroidManifest.xml`、`app/src/main/res/**`、`.github/workflows/ci.yml`

## 变更与安全护栏

- **代码格式门禁（Spotless + ktlint）**：根目录 `.editorconfig` 与 `gradle.properties` 中的 `kotlin.code.style=official` 对齐（4 空格缩进、UTF-8、LF、去除行尾空格、禁用通配符导入、兼容 `@Composable` PascalCase 函数命名）。提交前请运行 `./gradlew spotlessApply` 并确保 `./gradlew spotlessCheck` 在开启 Configuration Cache 模式下通过。
- **严格警告门禁（零警告策略）**：`app/build.gradle.kts` 已启用 Kotlin 编译器 `allWarningsAsErrors = true` 与 Android Lint `warningsAsErrors = true`（仅对 `GradleDependency`、`NewerVersionAvailable`、`AndroidGradlePluginVersion`、`OldTargetApi`、`ChromeOsAbiSupport` 等外部版本提示或已知平台架构约束配置 `disable`）。所有代码、资源与 API 兼容性警告均会阻断构建，禁止通过全局关闭警告或宽泛 `@Suppress` 绕过检查。
- **Gradle Wrapper**：所有 CI/Release 工作流均通过 `gradle/actions/setup-gradle` 的 `validate-wrappers: true` 统一执行 Wrapper 校验。升级 Gradle 版本时需执行两轮 `./gradlew wrapper` 并显式保留 `--gradle-distribution-sha256-sum`，确保 `gradle/wrapper/gradle-wrapper.jar` 与 `gradle/wrapper/gradle-wrapper.properties` 一致。
- **GitHub Actions 固定 SHA**：工作流中引用的所有 Action 均需固定为完整 40 位 commit SHA 并附 `# vX.Y.Z` 注释。
- **语言规范**：PR 标题、PR 说明、代码审查意见与文档默认使用简体中文，代码标识符、文件路径、Gradle 任务与技术专有名词保持英文。
