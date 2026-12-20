## 变更内容

<!-- 简要说明这个 PR 解决什么问题、做了哪些改动。关联 Issue：Fixes #... -->

## 验证

- [ ] `python3 tools/ci/check_repo_hygiene.py`
- [ ] `python3 tools/ci/check_docs_links.py`
- [ ] `bash tools/ci/check_wrapper.sh`
- [ ] `cd vm && ./gradlew :core-vm:testDebugUnitTest`（涉及 Kotlin/Java 改动时）
- [ ] 涉及原生/打包的改动已完成对应构建或真机验证

## 影响范围与风险

<!-- 说明可能影响到的模块、兼容性或已知限制。 -->
