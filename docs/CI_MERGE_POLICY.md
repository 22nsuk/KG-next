# CI 결과와 main 병합 조건

**워크플로 변경과 저장소 보호 설정은 별개다.**
`.github/rulesets/main-ci.json`은 검토·가져오기용 설정이며, 파일을 커밋하거나
PR을 병합하는 것만으로 GitHub의 보호 설정이 활성화되지는 않는다.
활성화는 아래의 검증 순서를 거친 저장소 관리자의 별도 작업이다.

## 하나의 필수 검사

main의 필수 상태 검사는 **`ci-required`** 하나로 유지한다. 모든 PR에서
`repository-checks`의 성공을 요구한다. 문서 전용으로 판정된 PR을 제외하면
script, Linux/Windows Java, Java 17, desktop과
engine-process matrix도 모두 성공해야 한다. macOS ARM64 클립보드 검사는 CI에 들지 않고
따로 실행한다(아래 "macOS 클립보드 검사는 CI 밖에서 매일 실행").

Fox Search Regression, B11 Speed Notice UI, Native Windows Engine Acceptance,
Acceptance integration(SGF UI·Linux CPU)은
기존 실행 본문을 가진 재사용 워크플로로 CI 안에서 호출한다. `ci-required`는
그 호출에도 `needs`를 연결하고 `always()`로 실행한다. 선택 판정이 성공하고
필요하다고 판정한 모든 검사 결과가 `success`여야 통과한다. 실패, 취소,
필요한 실행의 skip, 누락, 알 수 없는 결과는 통과시키지 않는다.

별도 수동 실행(`workflow_dispatch`)도 유지하지만, 그 결과를 PR CI의 실행
결과로 대신 사용하지 않는다. 수동 실행과 CI 호출은 concurrency group을
분리하여 같은 브랜치의 수동 실행이 병합 검사를 취소하지 않게 한다.
릴리스·배포·최종 패키지·유료 서비스·GPU 검증 범위는 확대하거나 축소하지 않는다.
특히 Native Windows 검사는 고정 소스에서 빌드한 CPU 엔진을 쓰며 모든 배포
카탈로그 엔진이나 GPU 패키지의 수용 검사를 대신하지 않는다.

### macOS 클립보드 검사는 CI 밖에서 매일 실행

`native-clipboard-macos`는 CI가 아니라 `macos-check.yml`(macOS Check)에서 실행한다. PR과 main push는
이 job을 시작하지 않는다. GitHub의 macOS arm64 runner가 자주 모자라, 배정받지 못한 job이 약 15분 뒤
취소되면서 다른 검사를 모두 통과한 CI 실행까지 실패로 남겼기 때문이다. 2026년 12월 1~23일에 실패나
취소로 끝난 이 저장소와 KataGo 포크의 CI 실행 275건 가운데 201건은 macOS runner 미배정만이 원인이었다.
같은 기간 미배정 비율은 평일 18시~다음 날 9시가 77%, 평일 9~18시가 22%, 주말이 1%였다(한국 시간).

- 네 시간마다(10:17부터 하루 여섯 번, 한국 시간) main의 최신 커밋을 검사한다. GitHub는 예약 실행을 몇 시간씩
  늦게 시작하므로 정확한 시각은 기대하지 않는다. 2026년 12월 24~26일에는 낮 네 번의 예약이 하루 두 번,
  17:42~23:26(한국 시간)에 시작됐고 여섯 번 가운데 두 번만 runner를 받았다. 그래서 특정 시간대에 몰지 않고 하루에
  고르게 나눈다.
- 같은 커밋으로 main에서 이 job이 이미 성공했으면 건너뛴다. tag나 다른 브랜치에서 수동으로 성공한 것은 세지
  않는다. 그 실행은 main의 Maven 캐시(seed)를 만들지 않기 때문이다. 실패나 취소 뒤에는 다음 예약에서 다시 시도한다.
- 실제 macOS 호스트에서 필수 사례의 누락·skip·실패·오류를 거부하는 기준과 증거 업로드는 그대로다.
  `continue-on-error`를 쓰지 않으므로 이 job이 실패하거나 취소되면 macOS Check 실행이 실패로 남는다.
- macOS 릴리스가 시작하는 Maven 캐시(seed)는 main에서 돈 이 검사가 만든다.
- macOS 동작을 바꾸는 PR은 병합 전에 PR head에서 수동으로 실행한다. `--ref`는 이 저장소의 브랜치와 tag만
  찾는다. 포크 PR의 브랜치 이름을 그대로 넣으면 실행되지 않거나, 이름이 같은 이 저장소의 브랜치(예: `main`)를
  검사한다. 포크 PR은 변경을 먼저 검토하고, head 커밋을 이 저장소의 임시 브랜치로 올려 실행한다.
  PR head에 `macos-check.yml`이 없으면 main을 먼저 반영한다.

  ```sh
  gh pr view <번호> --repo 22nsuk/KG-next --json isCrossRepository,headRefName,headRefOid
  # isCrossRepository가 false일 때 (이 저장소의 브랜치)
  gh workflow run macos-check.yml --repo 22nsuk/KG-next --ref <headRefName>
  # isCrossRepository가 true일 때 (포크 PR)
  git fetch https://github.com/22nsuk/KG-next.git refs/pull/<번호>/head
  git push https://github.com/22nsuk/KG-next.git <headRefOid>:refs/heads/macos-check/pr-<번호>
  gh workflow run macos-check.yml --repo 22nsuk/KG-next --ref macos-check/pr-<번호>
  # 실행이 끝난 뒤
  gh api "repos/22nsuk/KG-next/commits/<headRefOid>/check-runs?filter=all&per_page=100" --paginate \
    --jq '.check_runs[] | select(.name == "native-clipboard-macos") | [.name, .conclusion, .head_sha, .html_url] | @tsv'
  ```

  마지막 명령은 그 커밋에서 실행된 결과만 보여 준다. `native-clipboard-macos`가 `success`여야 PR head를
  검증한 것이다. PR에 새 커밋이 올라오면 다시 실행한다. 임시 브랜치는 확인한 뒤 지운다. 체크 결과는
  커밋에 남는다.
- 대가: macOS에서만 나는 회귀는 병합 뒤에 드러난다. runner 부족이 이어지면 하루를 넘길 수 있다.
- 보완: 릴리스 전에 릴리스 커밋에서 이 job이 성공했는지 확인한다. 성공한 결과가 없으면 그 커밋이나
  릴리스 tag에서 수동으로 실행하고, 성공한 결과 없이 릴리스하지 않는다.
  [릴리스 체크리스트](RELEASE_CHECKLIST.md)의 "1. 发布前"에 적었다.
- 다른 job은 같은 이유로 빼지 않는다. 빼야 한다면 이 절처럼 이유·대가·보완을 적고
  CI·`ci_acceptance.py`·테스트·문서를 함께 고친다.

### 릴리스할 커밋에 전체 main CI가 없는 경우

자동 병합으로 들어간 커밋에는 push CI가 없고, 대부분의 병합에서는 push CI가
[실행 job을 되풀이하지 않는다](#pr에서-시험한-내용-그대로면-main에서-되풀이하지-않기). 그런 커밋을
릴리스하려면 같은 CI 워크플로를 수동으로 실행한다.
PR head나 테스트 병합 SHA가 아니라 GitHub에 실제로 병합된 커밋의 40자리 SHA를 `SHA`에 넣는다.
그 커밋이 아직 main 끝에 있을 때만 다음 명령으로 전체 CI를 시작할 수 있다.

```sh
gh workflow run ci.yml --repo 22nsuk/KG-next --ref main -f expected_sha="${SHA:?}"
```

입력은 대조용이다. GitHub가 선택한 main 커밋·워크플로·체크아웃과 일치하지 않으면 실패한다.
문서 변경도 모든 실행을 요구한다. main이 이미 이동했다면 이전 SHA를 새 결과로 대신하지 않는다.
릴리스 후보를 다시 정하고 그 SHA의 검증을 마칠 때까지 릴리스하지 않는다.
실행 요청은 성공 증거가 아니다. 같은 저장소의 `ci.yml` 실행 하나에서 main·대상 SHA·전체 성공과
`ci-required`의 실제 성공을 확인한다. 실행 job을 건너뛴 push CI도 전체 성공으로 보이므로 `java-linux` 같은
실행 job이 `skipped`가 아니라 성공했는지 본다. 개별 수동 검사나 PR 결과는 인정하지 않는다. macOS는 CI에 들지 않으므로
같은 SHA의 `native-clipboard-macos` 성공을 macOS Check 실행에서 따로 확인한다.

## 선택과 생략

### 시간이 긴 job은 나눠 실행

`java-linux`와 `java-windows`는 matrix로 네 묶음, `desktop-smoke`는 두 묶음으로 실행한다. `rest`는 다른 묶음의
목록에 없는 전부다. 새 시험은 따로 등록하지 않아도 정확히 한 묶음에서 실행된다.

| job | 목록 묶음 | `rest` |
| --- | --- | --- |
| `java-linux`, `java-windows` | `engine`: `run_local_ci.py`의 `JAVA_ENGINE_PACKAGES`(`analysis`, `util`) 아래의 클래스에서 `JAVA_LIFECYCLE_CLASS`를 뺀 것<br>`lifecycle-1`, `lifecycle-2`: 그중 가장 오래 걸리는 `JAVA_LIFECYCLE_CLASS` 하나를 메서드 이름의 끝 글자로 나눈 것. 앞 묶음은 `a`~`e`로 끝나는 메서드, 뒤 묶음은 나머지 전부 | 나머지 클래스와 모든 `*IT` |
| `desktop-smoke` | `races`: `DESKTOP_RACE_METHODS`의 클래스를 한 번 전부 실행한 뒤, 경쟁 사례를 두 번 더 실행 | `DESKTOP_TESTS`의 나머지 클래스 |

- `ci-required`의 `needs`와 `EXECUTION_JOBS`의 이름은 그대로다. 모든 묶음이 성공해야 그 job이 `success`가 된다.
- Java 묶음은 끝날 때 보고서를 소스와 대조한다. 자기 몫인데 보고서가 없는 클래스나 다른 묶음의 클래스가
  있으면 실패한다. `lifecycle-1`과 `lifecycle-2`는 메서드까지 같은 방법으로 대조한다.
  `test_run_local_ci.py`는 모든 묶음의 선택 규칙을 실제 시험 소스에 적용해 겹침과 누락이 없는지 보고,
  `test_ci_acceptance.py`는 `ci.yml`이 모든 묶음을 한 번씩 실행하는지 본다.
- 산출물 이름 끝에는 묶음 이름이 붙는다(예: `windows-java-diagnostics-engine`).
- 로컬에서 `--part` 없이 실행하면 지금처럼 전부 실행한다.
- 묶음을 더 늘리기 전에 동시에 실행할 수 있는 job 수(계정 전체에서 20개)를 함께 계산한다. PR 한 건이 23개를
  쓰므로(짧은 job이 먼저 끝나 한꺼번에 도는 것은 이보다 적다), 병합 직후 main의 CI와 겹치면 job을 늘린 만큼
  기다리는 시간도 늘어난다.

### 기본 검사의 실행 횟수와 책임

- `native-clipboard-macos`는 실제 AppKit 클립보드 변경 감지와 별도 프로세스의
  복사를 검사한다. `SgfCopyDesktopTest`는 디스플레이를 필수로 요구하며,
  `ClipboardCopyTest`와 함께 `native-clipboard` 그룹에서 실행한다. 실제 macOS 호스트와
  두 클래스의 필수 사례 성공을 요구하며 누락·skip·실패·오류는 통과시키지 않는다.
  이 job은 CI가 아니라 macOS Check에서 실행한다(위 절). ARM64 runner 미배정은 시험 실패와
  구분하되 성공으로 대체하지 않으며, 릴리스 전 확인에서 다시 실행해 성공을 받는다.
- `WholeGameAnalysisDialogLayoutTest`의 레이아웃·분석 출처 UI·저장 결과 완료 사례는 같은 Java·폰트·화면을
  사용하는 desktop 전체 검사에 포함한다. 별도 runner와 컴파일은 제거하고, 필수 사례와
  `target/provenance-ui`의 화면 증거는 유지한다. 경쟁 조건 반복 목록에는 추가하지 않는다.

- 데스크톱 전체 검사는 한 번 실행하고, `desktop-races`에 선언된 사례를 두 번 더
  실행한다. 추가 반복은 시작 시 EDT 소유권, 저장·종료, 분석 창 수명, 트리 게시,
  저장 목록 worker, HumanSL의 늦은 완료에 집중한다.
  이 사례들은 전체 검사에도 포함되어 총 세 번 실행된다. 나머지 데스크톱 사례의
  실행 빈도는 세 번에서 한 번으로 줄어들므로 그 범위의 간헐적 오류 탐지 기회도 줄어든다.
- 검색 탐색은 native/custom 메뉴를 각각 한 번 실행한다. 외부의 다섯 번 반복만
  제거하며, 같은 세션에서 취소·재열기와 상태 보존을 확인하는 내부 반복은 유지한다.
- 엔진 프로세스 smoke는 Linux/Windows `engine-process` 검사에서 각각 실행한다.
  동일 사례를 desktop에서 추가 실행하지 않는다. 두 플랫폼의 23개 필수 사례 판정은 유지한다.
- Windows 자격 증명 검사는 전체 Maven `verify`에 포함한다. 별도 선행 실행은
  제거하되, 실제 Windows 호스트에서는 profile과 무관하게
  `PlatformCredentialStoreTest.windowsDpapiRoundTripsAcrossRealNativeCalls`의
  성공을 요구한다. 필수 사례의 누락·skip·실패·오류는 Java 검사를 실패시킨다.

전체 desktop 보고서와 추가 반복 보고서는 서로 다른 디렉터리에서 수집한다.
CI는 성공한 각 반복의 XML·probe를 `target/desktop-smoke/races-1/`, `races-2/`에
보존하며, 실패한 반복은 `races/`에 남긴다. 각 호출의 요약도 별도로 보존한다.
필수 사례의 성공 여부와 각 반복의 실패 전파는 기존과 같이 검사한다.

자동 저장 중단 검사의 28개 사례와 실제 파일·재시작 검증은 유지한다.
JDI 감시는 클래스 전체의 메서드 진입 이벤트 대신 지정 메서드의 첫 bytecode에
중단점을 설치한다. 프로세스를 강제 종료하는 `vm.exit`와 cleanup 실패 주입은
유지하며, 목표 메서드에 도달하지 못하거나 먼저 종료되면 검사가 실패한다.

### 문서 전용 PR과 전체 검사의 선택

`repository-checks`가 전체 Git 이력을 받아 PR base/head의 merge-base부터
head까지를 NUL 구분 파일명으로 비교한다. API의 파일 수 제한에 의존하지 않고,
삭제된 경로와 이름 변경 전후 경로를 모두 검사한다. diff나 SHA 해석이 실패하면
repository job이 실패한다. 실패를 문서 변경으로 간주하지 않는다.

PR 변경이 **루트 Markdown, `docs/`의 Markdown/reStructuredText, 또는
`docs/performance/` 아래의 비실행 측정 기록 CSV·JSON뿐**일 때만
`repository-checks`와 `ci-required`를 실행한다. repository 검사는 줄바꿈·로컬 링크·
엔진/모델 메타데이터와 CI 선택 정책을 검사하고, 문서를 실제로 읽는 다음 기존
Python 검사도 실행한다. 이 모듈은 portable scripts 그룹에서 repository 그룹으로
옮겨 전체 CI에서도 한 번만 실행한다.

- `test_validate_kg_metadata.py`: 메타데이터, 다국어 README, 패키지·지원 링크
- `test_windows_download_guidance.py`: 하드웨어별 Windows 다운로드 안내
- `test_validate_release_workflow_identity.py`: 릴리스 workflow와 체크리스트의 식별 정보
- `test_macos_signing_security.py`: macOS 서명 실패 처리와 문서의 일치
- `test_workflow_contracts.py`: CI·릴리스 workflow 연결 검사.
  실제 플랫폼 작업을 시작하기 전에 실행하며 scripts 그룹에서 중복 실행하지 않는다.

측정 기록 예외는 실행 코드나 설정에 적용하지 않는다. `docs/`의 다른 JSON·CSV,
코드·테스트·자원·엔진 카탈로그·빌드 도구·설정·알 수 없는 경로가 하나라도 바뀌면
기존 전체 검사를 실행한다. merge queue의 `merge_group`도 항상 전체 검사를 실행하고, main push는
아래 절의 기록을 확인했을 때만 생략한다. merge queue 이벤트 지원은 queue를 활성화하는 설정이 아니다.
문서 PR에서는 native Windows·Java·desktop 실행을 생략하므로 플랫폼 검증을
문서 PR마다 반복하지 않으며, 문서 소비 검사와 병합 후 main 전체 검사가 그 범위를 맡는다.

### PR에서 시험한 내용 그대로면 main에서 되풀이하지 않기

strict 규칙 때문에 병합한 내용은 PR에서 시험한 내용과 같다. 2026-12-23 이후 main 병합 85번이 모두 그랬고,
main CI가 실패한 11번은 같은 내용이 PR에서는 통과했다. main CI는 다음 PR의 CI와 동시 job 한도 20개를 나눠
써서, 겹치면 PR이 2~5분 더 걸렸다. 그래서 이미 시험한 내용의 main push는 실행 job을 건너뛴다.

- 근거: 모든 실행 job이 성공하면 `ci-required`가 시험한 트리(파일 내용 전체의 Git 해시)를 이름에 넣은 artifact
  `ci-passed-tree-<트리>`를 14일 동안 남긴다. main push는 자기 트리의 기록이 있을 때만 건너뛴다.
  기록은 PR의 코드가 쓰므로, 그 `ci.yml` 실행이 이 트리를 대상으로 했고 모든 job이 성공했는지를 GitHub에도 확인한다. PR의 head SHA나 성공 표시는 근거로 쓰지 않는다. PR의 CI는 head가 아니라 base에 합친
  결과를 시험하고, 문서만 바꾼 PR은 실행 job 없이 성공하기 때문이다.
- 예외: `MAIN_RUN_PATHS`(`pom.xml`, Maven wrapper, `.github/`, `.gitattributes`, 네이티브 엔진 빌드 스크립트,
  이 판정을 하는 `scripts/ci_acceptance.py`)가 바뀐 push는 기록이 있어도
  전체를 실행한다. PR이 저장한 캐시는 다른 PR이 읽지 못하므로, 캐시의 키가 바뀌는 병합은 main에서 저장해야 한다.
  실패한 job은 캐시를 저장하지 않고 다음 push도 대신하지 않으므로, 이 실행에서 실패한 job은 다시 돌린다.
- 기록이 없거나 git·API 조회가 실패하면 전체를 실행한다. 이유는 `repository-checks`의 "Select required CI
  execution" 단계에 적힌다. 건너뛴 push도 `repository-checks`와 `ci-required`는 실행한다.
- 한계: 러너 이미지가 바뀌어도 네이티브 엔진 캐시의 키가 바뀐다. 다음 전체 main 실행까지 PR마다 그 엔진을 3~5분 빌드한다.
- 대가: main에서 되풀이하던 만큼 불안정한 시험을 찾을 기회가 줄어든다. 불안정한 시험은 PR CI에서 찾는다.
- 보완: 릴리스할 커밋은 [수동으로 전체를 실행한다](#릴리스할-커밋에-전체-main-ci가-없는-경우).
- main push끼리는 서로 취소하지 않는다. 건너뛰는 push가 앞의 전체 실행을 취소하면 그 커밋의 결과와 캐시가 남지 않는다.

`ci_acceptance.py`가 CI의 모든 실행 job의 결과를 한 곳에서
판정한다. repository 검사가 성공하고 전체 실행 필요 출력(`acceptance_required`)이 정확히 `false`일 때만
선택 job의 `skipped`를 허용한다.
문서 PR도 실패·취소·결과 누락·알 수 없는 결과는 거부하며, dependency 목록이 정책과
달라도 실패한다. 선택 출력이 없거나 잘못되면 생략을 허용하지 않는다.
`ci-required`는 `always()`와, CI의 다른 모든 job에 대한 `needs`를 유지한다.
생략 가능한 job을 별도의 필수 검사로 등록하거나 workflow 자체에 경로 필터를
걸지 않는다. 필수 검사 결과가 보고되지 않아 PR이 계속 대기하는 상황을 피하기 위해서다.

### 캐시와 desktop 증거 보관

Native Windows Engine Acceptance에도 기존 Java job과 같은 Maven 의존성 캐시를
사용한다. 별도로 고정 native CPU 엔진과 SDK의 빌드 산출물을 캐시한다.
소스 저장소·SHA, runner 이미지·아키텍처, MSVC·Windows SDK와 실제 빌드 도구의
SHA-256, SDK 경로·환경, 빌드 스크립트·의존성 lock·workflow의 옵션을 키에 반영한다.
정확한 키가 일치할 때만 컴파일을 생략하고, 키가 다르거나 복원에 실패하면 깨끗이
다시 빌드한다. 다른 키를 대안으로 재사용하는 `restore-keys`는 설정하지 않는다.

캐시에는 SDK prefix, 엔진 실행 파일, 빌드 receipt·로그·CMake 설정·라이선스만 넣는다.
고정 소스 checkout 검증은 항상 실행하고, 캐시 적중 시에도 SDK 전체 파일·lock과
실행 파일의 해시를 확인하는 기존 패키지 감사, PE 의존성 검사, 개발용 PATH를 제거한
엔진 실행을 다시 수행한다. 감사 오류는 검사를 실패시킨다.
`MoveFocusNativeAcceptanceIT`의 1개 사례와 `EngineGameParametersAcceptanceIT`의
2개 사례도 매번 실제 Windows 앱·엔진으로 실행하며 누락·skip·실패를 허용하지 않는다.
캐시는 작업 전체가 성공한 뒤에만 저장한다. 패키지 감사와 인수 결과는 캐시하지 않는다.

캐시 적중 시 `source-build.json`과 빌드 로그는 원래 빌드의 증빙이며,
`source-package.json`과 인수 검사 보고서는 현재 실행의 증빙이다.
`native-engine-cache-inputs.json`과 Actions의 복원·빌드·감사 단계 시간을 함께 확인하여
새 키의 첫 빌드와 같은 키의 재사용 비용을 비교한다. 실제 절감 시간은 runner와 캐시
전송 비용에 따라 달라지며, 캐시 도입 전 빌드 시간만으로 절감량을 단정하지 않는다.
전체 Linux/Windows Java 검증의 JaCoCo 산출물은 묶음별로 모두 유지하되 7일 보관한다. 각 보고서에는 그 묶음에서
실행한 시험만 반영된다. 함께 넣은 모든 묶음의 `jacoco.exec`를 `jacoco:merge`로 합치면 전체 값을 얻는다.
CPU archive 전달용 artifact도 유지한다. 별도 Java 17·macOS 검사는 사용하지 않는
coverage 수집을 끄고 실제 시험과 JUnit·probe 증거를 보존한다.
Linux/macOS 릴리스 ZIP·DMG의 Actions 복구 사본은 재압축하지 않고 7일 보관한다.
Draft Release의 실제 배포 자산과 run-bound provenance의 내용·검증·7일 보관은 바꾸지 않는다.

성공한 desktop artifact는 7일 보관한다. 최초 전체 검사의 이미지는 모두 유지하고,
추가 두 반복의 `races-1/**/*.png`, `races-1/**/*.bmp`, `races-2/**/*.png`,
`races-2/**/*.bmp`만 업로드에서 제외한다. 테스트 중 이미지 생성·읽기 검증과
각 반복의 XML·텍스트·SGF·로그·result·lifecycle 증거는 그대로 유지한다.
실패·취소 시에는 진행 중인 `races/`를 포함한 전체 desktop 증거를 14일 보관하도록
업로드를 시도한다. 반복별 경로는 유지하며, artifact는 `desktop-smoke-races`와 `desktop-smoke-rest`로 나뉜다.
작은 local CI JSON/Markdown 요약은 성공 여부와 무관하게 14일 보관하며, 실행 SHA·
명령·결과·JUnit 집계로 해당 실행을 식별한다.

### Dependabot 업데이트 묶음

기존 `.github/dependabot.yml`의 Maven·GitHub Actions 주간 검사와 생태계별
버전 업데이트 PR 상한 5개를 유지한다. 월요일 09:00 UTC(한국 시간 18:00)에
일반 minor/patch 버전 업데이트를 생태계별 한 묶음으로 제안한다.
major 업데이트는 개별 PR로 남기며, 이 그룹 설정은 보안 업데이트에 적용하지 않는다.
자동 병합이나 기존 CI 생략은 추가하지 않는다.

`me.friwi:jcefmaven`은 일반 Maven 묶음에서 제외하고 개별 제안을 유지한다.
JCEF는 POM뿐 아니라 네이티브 번들·릴리스 핀·체크섬을 함께 갱신해야 하므로,
다른 의존성 업데이트와 분리해 [기존 업그레이드 절차](DEPENDENCY_UPGRADE.md)를 따른다.
KataGo 소스 SHA와 사용자 정의 SDK JSON·번들 체크섬은 이 설정의 자동 갱신 대상이 아니다.
Maven 생태계 검사는 `pom.xml`만 갱신하므로 Maven Wrapper가 고정한 Maven 버전과 체크섬도 마찬가지다.
[Maven Wrapper 업그레이드 절차](DEPENDENCY_UPGRADE.md#maven-wrapper-升级)에 따라 수동으로 올린다.

포크에서는 설정 파일 존재와 실제 Dependabot 활성화가 별개다.
관리자는 GitHub의 Dependabot version updates 활성화 상태와 최근 업데이트 작업을
확인해야 한다. 설정 PR만으로 서비스 활성화나 업데이트 PR 생성을 확인했다고 간주하지 않는다.
공식 기준: [그룹 옵션](https://docs.github.com/en/code-security/reference/supply-chain-security/dependabot-options-reference#groups),
[포크의 버전 업데이트 활성화](https://docs.github.com/en/code-security/how-tos/secure-your-supply-chain/secure-your-dependencies/configure-version-updates#enabling-version-updates-on-forks).

## pr-risk-gate 자동 병합 (시험)

`.github/pr-risk-gate/config.toml`의 `mode`가 `enforce`이고 `pr-risk-gate-merge.yml`이
main에 있는 동안, 게이트가 `auto`로 분류한 PR은 사람의 병합 없이 main에 들어간다.
시험 운영이며, 끄는 방법은 이 절의 끝에 있다.

- 대상: 신뢰 작성자의 PR 가운데 문서만 바꾼 것과, 허용된 Java 코드·번역 자원을 테스트와 함께
  작게 바꾼 것. 기준은 `config.toml`의 `safe`·`safe_with_tests`·`limits`이며 `review`와
  `critical`은 지금처럼 사람이 병합한다.
- 조건: 그 커밋의 검사가 모두 끝났고 실패·취소·대기가 하나도 없어야 한다. `ci-required`보다
  좁다. macOS Check는 PR에서 자동으로 돌지 않으므로 보통 여기에 들지 않는다. PR 브랜치에서 수동으로
  실행했다가 실패하거나 runner를 받지 못해 취소되면, `ci-required`가 통과해도 자동 병합하지 않는다.
  그 job만 다시 실행하거나 사람이 병합한다.
- 독립 리뷰: 막는 리뷰가 있으면 병합하지 않는다. 막는 리뷰는 GitHub의 변경 요청, `[P0]`~`[P2]` 지적이 있는
  자동 리뷰, 본문 맨 앞이나 맨 끝에 `<!-- gate:review block -->` 표식이 있는 리뷰다. `[P3]`은 막지 않는다.
  자동 리뷰와 표식은 설정의 `authors.trusted`에 든 작성자가 쓴 것만 읽는다.
  - 리뷰가 없는 PR은 기다리지 않고 위 조건만으로 병합한다.
  - 자동 리뷰나 표식으로 막힌 PR은 새 커밋을 올리면 풀리고, 다시 검사 결과만 본다. main을 합친 커밋은 세지 않는다.
    지적을 제대로 고쳤는지는 판단하지 않는다. 변경 요청은 GitHub에서 승인하거나 철회해야 풀린다.
- 서버 규칙은 그대로다. `ci-required`와 strict 최신 base 검사를 우회하지 않으므로, base보다
  뒤처진 PR의 병합 요청은 GitHub이 거절한다. 게이트 코멘트에 거절 이유와 할 일(브랜치 갱신 명령 등)이 남는다.
  게이트가 브랜치를 직접 갱신하지는 않는다.
- 대가: 병합은 워크플로 토큰(`GITHUB_TOKEN`)이 한다. GitHub은 이 토큰이 만든 push로 새
  워크플로를 시작하지 않으므로, 자동 병합된 커밋에서는 main push CI가 돌지 않는다. 그 내용은 strict
  규칙에 따라 PR CI가 통과시킨 것과 같다. macOS Check는 예약 실행이라 영향받지 않는다. 릴리스 전 확인은
  [릴리스 체크리스트](RELEASE_CHECKLIST.md)대로 릴리스 커밋에서 한다.
- 멈추기: PR 하나는 `gate:hold` 라벨을 붙인다. 전체는 `mode`를 `observe`로 되돌리고
  `pr-risk-gate-merge.yml`을 지운 PR을 병합한다(스킬의 `install.py --enforce off`).

## 저장소 보호 적용 순서

1. 수정 PR의 정확한 head/테스트 병합 커밋에서 `ci-required`와 선택된 실행들을
   확인한다. 이 변경은 워크플로 파일을 수정하므로 네 보조 검사가 모두 필요하다.
2. 승인된 병합 후 해당 main SHA의 push CI에서 실행 job이 `skipped`가 아니라 성공했는지도 확인한다.
3. 현재 repository ruleset/branch protection을 읽고 원래 설정을 보존한다.
   접근 오류를 보호 설정 부재로 해석하지 않는다. 이미 같은 이름의 규칙이 있으면
   무작정 새 규칙을 중복 생성하거나 기존 규칙을 덮어쓰지 않는다.
4. GitHub Settings → Rules → Rulesets에서
   [`main-ci.json`](../.github/rulesets/main-ci.json)을 가져온 뒤 내용을 확인하고 적용한다.
   대상은 `refs/heads/main`, enforcement는 `active`, bypass actor는 없다.
   PR을 요구하되 필수 승인 수는 0으로 유지한다. `ci-required`의 출처는
   GitHub Actions(`integration_id=15368`), strict 최신 base 검사는 활성화한다.
   이 App ID는 이 저장소의 기존 실제 `ci-required` check run에서 확인한 값이다.
5. 저장 후 규칙을 다시 읽어 실제 enforcement·대상·예외·필수 검사·strict 값을
   확인한다. PR 화면에서 필수 검사 누락/실패 및 오래된 base가 병합을 막는지 확인한다.
   설정 JSON 검증이나 녹색 CI만으로 이 단계를 완료했다고 보고하지 않는다.

규칙과 적용된 main 규칙은 다음 읽기 전용 명령으로 확인할 수 있다.

```sh
gh api repos/22nsuk/KG-next/rulesets
gh api repos/22nsuk/KG-next/rules/branches/main
```

이 제안은 승인 인원 증가, CODEOWNERS 변경, 서명, 선형 이력, release 배포 정책을
추가하지 않는다. 서버 측 규칙이 활성화되기 전에는 CI 실패를 자동으로 병합 차단하는
기능까지 완료된 것이 아니다.

## Linux 화면 검사 준비

엔진 프로세스·데스크톱·분석 UI·Fox·SGF 인수 검사의 Ubuntu 화면 준비 단계는
기존 미러 helper의 `--install` 경로를 사용한다.
패키지 다운로드 한 번에 120초를 허용하고, APT 오류(100)나 다운로드 시간 초과(124)면
runner에 이미 등록된 기본 미러 우선순위로 한 번 더 시도한다. 미러 주소·서명 검사와
기존 다운로드 캐시는 유지한다. 취소·강제 종료·알 수 없는 실행 오류는 재시도하지 않는다.
두 다운로드가 모두 실패하면 설치와 테스트를 진행하지 않고 해당 검사를 실패시킨다.

시간 제한은 [`apt-get --download-only`](https://manpages.debian.org/testing/apt/apt-get.8.en.html)
단계에만 적용한다. 다운로드가 완료된 뒤 `--no-download`로 설치하여 dpkg 실행 중
다운로드 예산 때문에 강제 종료하지 않는다. 작업 전체와 테스트 단계의 시간 제한은
유지하며, helper에 옵션을 전달하지 않는 기존 호출은 미러 우선순위만 설정한다.

## 검증과 변경 관리

```sh
python3 -m unittest discover -s scripts -p test_ci_acceptance.py -v
```

검사는 전체 diff, 삭제·이름 변경, 300개 초과 경로, 문서 전용 PR, 자원/엔진
카탈로그 변경, 잘못된 SHA, Git 실패, 누락된 선택 출력, 모든 실행 상태의 판정을
다룬다. 워크플로 연결과 ruleset 템플릿도 검사한다. 이 Python 검사의 성공은 실제
GitHub Actions 실행이나 서버 규칙 활성화의 증거가 아니다.

필수 검사 이름이나 수용 기준을 바꿀 때는 CI·ruleset·문서를 함께 검토한다.
회귀 검사 실패를 숨기기 위한 skip/neutral, 타임아웃 확대, 보호 해제는 하지 않는다.
회수가 필요하면 작동하는 `ci-required`와 승인된 검증 범위를 유지하며, 서버 설정의
변경은 원래 값과 이유를 기록한 별도 관리 작업으로 수행한다.

공식 동작 기준:
[필수 상태 검사](https://docs.github.com/en/pull-requests/how-tos/merge-and-close-pull-requests/troubleshooting-required-status-checks),
[ruleset 규칙](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/available-rules-for-rulesets),
[검사 이름 규칙](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-rulesets/troubleshooting-rules).

## 운영 변경 판단

- 플랫폼별 실제 네이티브 동작과 Java 17 호환성은 중복으로 간주하지 않는다.
- PR 전체 diff를 검사하고 merge queue는 전체 검증을 유지한다. main push는 모든 실행 job이
  같은 트리에서 성공한 기록이 있을 때만 생략한다.
- 사례 수 자체를 고정하기보다 이름별 실행·성공과 선택 목록의 중복·부분집합 관계를 검사한다.
  전체 JUnit 보고서의 실패·오류는 Maven 종료 코드와 별도로 거부한다. Headless에서 허용된
  선택적 GUI skip과 명시한 필수 사례의 skip은 구별한다.
- Runner 배정 실패는 실패 작업만 간격을 두고 재시도한다. 실제 테스트 실패는 먼저
  진단하며, 반복 재실행으로 성공 결과만 남기지 않는다. 외부 용량 부족을 숨기기 위한
  timeout 확대·Intel 대체·무제한 자동 재시도는 도입하지 않는다. CI에서 뺀 것은
  macOS 클립보드 검사 하나다. 실패를 숨긴 것이 아니라 확인 시점을 매일의 예약 실행과 릴리스 전으로
  옮겼다("macOS 클립보드 검사는 CI 밖에서 매일 실행"). 예약 실행은 실제 시험이 실패한 뒤에도 다음
  시각에 다시 돌므로, 뒤에 성공했더라도 앞의 실패를 먼저 진단한다.
