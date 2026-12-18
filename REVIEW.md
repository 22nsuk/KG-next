# REVIEW.md

이 저장소의 변경을 리뷰할 때 지킬 규칙이에요. 일반 원칙이 아니라 **이 저장소에서만 통하는 것**을 적어요.
코드만 읽어서는 알 수 없는 것, 전에 실제로 문제가 됐던 것이 여기 들어가요.

## 규칙

<!-- 한 줄에 규칙 하나. 근거(리뷰 댓글, 커밋, 장애 기록 링크)가 없는 규칙은 넣지 않아요.
- **R-01** · `경로` · 지킬 것 · 확인: 명령 또는 파일:줄 · 근거: 링크
-->

- **R-01** · `scripts/run_local_ci.py`, `src/test/**` · 화면이 있어야만 검사되는 동작을 더하면 그 데스크톱 테스트를 `DESKTOP_TESTS`에 함께 등록한다. 헤드리스 게이트는 그 테스트를 건너뛰므로 등록이 없으면 CI가 보지 못한다 · 확인: `scripts/run_local_ci.py:63` · 근거: PR #251
- **R-02** · `src/test/**` · 비동기 결과를 기다리는 테스트는 다시 거짓이 될 수 있는 상태(`isLoaded` 등)만 폴링하지 않고 지워지지 않는 기록(로그 줄, 사라진 파일)도 조건에 넣는다. 진단 번들을 단정하기 전에는 `SharedDiagnosticLogs.awaitWriters`로 작성기를 기다리고, 시간 초과 메시지에는 무엇을 기다렸는지 적는다. 실패를 재시도나 시간 창 확대로 가리지 않는다(벽시계 역행으로 빠진 번들 기록은 제품이 실제로 잃는 기록이다) · 확인: `src/test/java/featurecat/lizzie/logging/SharedDiagnosticLogs.java:24`, `src/test/java/featurecat/lizzie/analysis/HiddenEngineDiagnosticBundleTest.java:218`, `src/test/java/featurecat/lizzie/gui/RetiredStrengthStartupDesktopTest.java:134` · 근거: PR #228, #230, #260
- **R-03** · `src/main/java/featurecat/lizzie/analysis/Leelaz.java` · 엔진 자동 재시작에서는 이전 reader의 종료 정리와 새 실행의 초기화가 겹칠 수 있다. 실행 상태는 binding 확정 동기화 경계에서 바꾸고, 큐에 넣은 명령의 소유권을 쓰기 직전에 다시 볼 때는 소유자가 성공으로 끝나 넘겨준 경우와 실패·교체된 경우를 구분한다 · 확인: `src/test/java/featurecat/lizzie/analysis/LeelazReaderIncarnationTest.java`, `src/test/java/featurecat/lizzie/analysis/SshSharedDiagnosticIntegrationTest.java` · 근거: PR #235, #243
- **R-04** · `src/main/java/featurecat/lizzie/analysis/**` · 엔진 이름 판정에 분기를 더하거나 지우면 `engineNameTurnsOnOnlyItsOwnProtocolFlags` 표에 그 이름의 행을 함께 고친다. 공용 GTP 엔진의 예로는 이름 분기가 없는 이름(GNU Go 등)을 쓴다 · 확인: `src/test/java/featurecat/lizzie/analysis/EngineManagerInitialStartupSynchronizationTest.java:5396` · 근거: PR #255
- **R-05** · `src/main/java/featurecat/lizzie/analysis/Leelaz.java`, `src/main/java/featurecat/lizzie/analysis/KataGoSearchLimitRestore.java` · 엔진 프로세스에 남는 설정을 바꾸는 명령(`kata-set-param` 등)에는 되돌릴 짝을 함께 둔다. 되돌릴 때는 값만이 아니라 키가 있었는지와 시계처럼 읽을 수 없는 상태도 새 프로세스와 같게 한다. 바꾸기 전 값은 같은 명령 줄에서 바꾸는 명령보다 앞서 읽고, 기한을 둔 읽기가 실패하면 잡아 둔 상태를 풀어 다음 시도가 다시 읽게 한다. 무제한 값은 다른 한도가 있을 때만 보내고(그 한도는 KG-next 설정이 아니라 엔진에 있을 수 있다), 읽은 현재 값이 다른 기능이 잠시 바꿔 둔 값인지는 답을 처리하는 순서에서 본다 · 확인: `src/main/java/featurecat/lizzie/analysis/KataGoSearchLimitRestore.java:32`, `src/test/java/featurecat/lizzie/analysis/KataGoSearchLimitRestoreTest.java`, `src/test/java/featurecat/lizzie/analysis/LeelazReadBoardGmaTest.java` · 근거: PR #261, #267
- **R-06** · `src/main/java/**` · 응답 기한처럼 경과 시간을 재는 기한은 벽시계를 따르는 `java.util.Timer`가 아니라 `nanoTime`으로 기다리는 `GtpResponseTimeoutScheduler`에 건다. 이 규칙 전부터 있던 `java.util.Timer` 기한은 그 코드를 고칠 때 옮긴다 · 확인: `git diff origin/main... -- src/main | grep -n "new Timer("`에 새 `java.util.Timer` 기한이 없다, `src/main/java/featurecat/lizzie/analysis/Leelaz.java:23698` · 근거: PR #268
- **R-07** · `src/main/java/featurecat/lizzie/analysis/AnalysisEngine.java`, `docs/performance/**` · 전체 기보 분석의 성능 변경은 전송량과 분석 시간을 따로 재고, 일부 오류는 전송된 줄 수가 아니라 노드에 실제로 남은 방문 수로 비교한다. 다른 설정을 함께 바꿔야 켜지는 기능(트리 재사용과 `ignorePreRootHistory=false` 등)은 그 설정만 바꾼 대조군을 따로 두고 잰다 · 확인: `docs/performance/2026-12-15-local-json/README.md`, `docs/performance/2026-12-18-local-json-turn-reuse/README.md:5` · 근거: PR #271, #278
- **R-08** · 사용자 파일을 지우거나 다시 쓰는 코드와 그 테스트(`src/main/java/featurecat/lizzie/Retired*.java` 등) · 기능을 지울 때는 그 기능이 사용자 파일(SGF 등)에 남긴 데이터의 표시 경로를 남기고, 저장해도 그 데이터가 바뀌지 않는다는 테스트를 둔다. 링크가 아닌 폴더인지는 `Files.isDirectory(path, NOFOLLOW_LINKS)`로 끝내지 않고 `isOther()`(Windows 정션)도 거르며, 정션은 `mklink /J`로 따로 시험한다. 테스트에서 남아야 할 비슷한 이름은 대소문자만 다르게 만들지 않고(Windows와 기본 macOS는 가리지 않는다), "다시 쓰지 않는다"는 테스트는 앱이 쓰는 형식과 다른 바이트로 파일을 준비한다 · 확인: `src/main/java/featurecat/lizzie/RetiredFolders.java:23`, `src/test/java/featurecat/lizzie/RetiredCaptureTsumeGoHelperTest.java:114` · 근거: PR #256, #257, #260
- **R-09** · `src/main/java/featurecat/lizzie/analysis/remote/PlatformCredentialStore.java` · 외부 비밀 도구(`secret-tool` 등)에 값을 넘기고 돌려받는 처리(줄바꿈, 끝 공백, 종료 코드)를 바꾸면 테스트의 가짜 도구가 아니라 도구 소스와 실제 바이너리로 확인한다 · 확인: `src/main/java/featurecat/lizzie/analysis/remote/PlatformCredentialStore.java:218`, `:264` · 근거: PR #258
- **R-10** · `scripts/release_asset_topology.py`, `scripts/katago_source_targets.py`, `src/main/resources/katago-assets.json` · 릴리스 단위나 엔진 대상을 없앨 때는 목록에서 지우는 데서 그치지 않는다. 그 이름의 자산이 릴리스에 다시 올라오면 예상 밖 자산으로 막히는지, 그 대상을 감지하던 경로가 "없는 자산" 오류가 아니라 지원하지 않는다고 말하고 자산을 요청하지 않는지를 그 이름으로 테스트한다 · 확인: `scripts/test_release_asset_topology.py:174`, `scripts/test_prepare_katago_source_assets.py:158`, `src/main/java/featurecat/lizzie/util/KataGoAutoSetupHelper.java:4153` · 근거: PR #229, #242
- **R-11** · `README.md`, `README_EN.md`, `README_JA.md`, `README_KO.md`, `docs/RELEASE_NOTES_TEMPLATE.md` · 패키지에 복사되는 README 넷에 새로 쓰는 링크는 패키지에 없는 경로(`docs/` 등)를 상대 링크로 가리키지 않는다. 릴리스 노트에 넣는 그림·링크 주소는 브랜치가 아니라 릴리스 태그나 커밋으로 고정한다(템플릿의 그림은 `scripts/test_windows_download_guidance.py:220`이 검사한다) · 확인: 복사 목록 `scripts/package_release.sh:290`, `scripts/package_macos_dmg.sh:230`, `scripts/package_windows_exe.sh:430`, `scripts/assemble_windows_dual_cuda.py:32` · 근거: PR #276
- **R-12** · `.github/workflows/build-*-release.yml` · 릴리스 워크플로가 쓰는 명령이 러너 이미지의 소프트웨어 목록에 없으면(Git Bash에 딸려 오던 `unzip` 등) 그 워크플로에서 직접 설치한다. 릴리스 워크플로는 수동 실행으로만 돌아 PR CI가 이것을 잡지 못한다 · 확인: `.github/workflows/build-windows-release.yml:82` · 근거: PR #277
- **R-13** · `.github/pr-risk-gate/config.toml` · 게이트 설정에 새 키를 쓰는 PR은 그 키를 아는 `gate.py`를 같은 PR에 올린다(게이트는 기본 브랜치의 `gate.py`로 설정을 읽고 모르는 키를 거부한다). `critical_except`로 뺀 파일은 `paths.review`에도 적는다(예외 파일은 뒤의 규칙을 받아, 조건부 통로의 테스트로 세어지면 auto가 될 수 있다) · 확인: `.github/pr-risk-gate/config.toml:60`과 `:121` · 근거: PR #262

## 검사

<!-- 리뷰 전에 돌릴 명령. .github/pr-risk-gate/config.toml의 checks.commands와 같게 유지해요. -->

## 리뷰하지 않는 것

<!-- 린터와 CI가 이미 잡는 것(포매팅, import 순서 등). 리뷰어가 시간을 쓰지 않게 적어 둬요. -->

- Maven을 래퍼로 부르는지, Windows 단계가 `./mvnw.cmd`를 부르는지, job마다 다른 캐시 이름과 같은 OS의 seed: `scripts/test_maven_build_policy.py`가 본다(PR #226, #227).
- `DESKTOP_TESTS`에 등록한 테스트가 실제로 돌았는지(매개변수가 붙어 바뀐 보고서 이름 포함): `scripts/run_local_ci.py`의 필수 사례 대조가 본다(PR #257).

<!-- 아래 표식은 PR 본문의 "다음에도 지킬 것"을 어디까지 검토했는지예요. 그 뒤에 머지된 PR의 줄이 쌓이면 게이트 코멘트가 알려 줘요.
     최신 기본 브랜치를 받은 저장소 루트에서 `python .github/pr-risk-gate/learn.py upkeep`으로 모아 보고,
     규칙으로 옮기거나 버린 뒤 그 명령이 출력한 표식 줄을 이 주석 아래에 그대로 적어요.
     (형식: gate:lessons-through 뒤에 시간대가 적힌 시각. upkeep은 한국 시각으로 적어요(예: 2026-12-11T20:21:36+09:00).
     날짜만 적은 표식은 그날 적은 뒤 머지된 PR까지 덮게 돼서 쓰이지 않아요. 한 줄 안에서 닫고, 이 꼴이 아니거나 아직 오지 않은
     때의 표식도 쓰이지 않아요. 표식이 없으면 수동 upkeep은 전체 병합 이력을 봐요.) -->
<!-- gate:lessons-through 2026-12-18T23:43:41+09:00 -->

<!-- 보정 표식: audit --calibrate의 전체 결과를 검토하고 확정한 뒤, 출력한 gate:calibrated 표식을 여기 아래에 적어요.
     설정을 유지하기로 한 때도 적어요. 같은 저장소/기본 브랜치/설정 커밋에서만 다음 주기의 기준으로 쓰여요. -->
