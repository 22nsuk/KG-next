# KG-next

**KataGo를 활용한 한국어 중심의 바둑 복기·분석 프로그램입니다.**

[LizzieYzy Next](https://github.com/wimi321/lizzieyzy-next)를 기반으로 분석 제한의 탐색 재사용, 한국어 표현과 글꼴, 제품 이름 및 모델 설정을 개선하는 포크입니다. 원본의 저작권과 GPL 라이선스를 유지합니다.

[릴리스](https://github.com/22nsuk/KG-next/releases) · [문제 보고](https://github.com/22nsuk/KG-next/issues) · [English](README_EN.md) · [中文](README_ZH_CN.md) · [라이선스](LICENSE.txt)

> **배포와 소스를 구분해 주세요.** 이 저장소의 변경을 원본 프로젝트에서 이미 배포한 설치 파일에 적용된 기능으로 간주하면 안 됩니다. KG-next 설치 파일은 이 저장소의 릴리스에서 확인하고, 아직 없으면 아래 절차로 소스를 빌드하세요. 원본 앱의 자동 업데이트로 포크를 덮어쓰지 않도록 앱의 업데이트 메뉴는 KG-next 릴리스 페이지를 안내합니다.

## 주요 기능

기보를 열어 승률·우세 집수·후보 수·변화도·영역 점유를 확인하고, 전체 기보의 빠른 분석과 정밀 분석을 수행합니다. 기보 편집·저장, 독립 바둑판과 변화도 비교, 엔진 대국, 원본에서 제공하던 기보 수집 기능을 유지합니다. 외부 기보 서비스의 로그인·수집 동작은 서비스 상황과 실행 환경에 영향을 받습니다.

분석 모드 엔진 대국에서는 엔진 1·엔진 2의 **탐색 폭(WRN)과 공격성(PDA)**을 따로 정하고, 대국 중 **대국 파라미터** 창에서 변경할 수 있습니다. 실제 적용 응답을 확인한 뒤 진행하며, 배치 종료·중지 후 같은 엔진 프로세스의 원래 값으로 복원합니다. [사용 방법과 엔진별 지원](docs/ENGINE_GAME_PARAMETERS.md)을 참고하세요.

### 기능 검색으로 작업 찾기

도구 모음의 **기능 검색** 또는 **Ctrl+K**(macOS: **⌘K**)를 열어 작업 이름을 입력하세요. 방향키로 결과를 선택하고 Enter로 이동하며, Esc로 검색을 닫습니다.

| 검색어 예시 | 연결되는 작업 |
| --- | --- |
| `기보 열기`, `SGF 열기` | 기보 파일 열기 |
| `기보 저장`, `SGF 저장` | 현재 기보 저장 메뉴 |
| `기보 다른 이름으로 저장` | 저장할 파일 이름과 위치 선택 |
| `기보 복사`, `기보 붙여넣기` | SGF 클립보드 작업 |
| `정밀 분석` | 전체 대국 정밀 분석 |
| `대국 파라미터`, `탐색 폭`, `공격성` | 분석 모드 엔진 대국의 위치별 파라미터 창 |
| `엔진 파라미터` | 일반 고급 엔진 설정(Alt+D) |
| `바둑판 좌표` | 테마의 좌표 크기·굵기 설정 |

저장·붙여넣기처럼 현재 기보에 영향을 주는 작업은 검색으로 해당 메뉴를 찾은 뒤 그 메뉴에서 실행합니다. 대국 파라미터는 분석 모드 엔진 대국이 진행 중이거나 일시 정지된 경우에 열 수 있으며, 사용할 수 없는 상태에는 검색 결과에 이유가 표시됩니다.

### 바둑판 좌표 크기·굵기

**설정 → 테마 → 선 및 글꼴 → 바둑판 좌표**에서 **표준 (100%)**, **크게 (140%)**, **아주 크게 (200%)**와 **굵게**를 선택하고 저장할 수 있습니다. 기능 검색에서 `바둑판 좌표`로도 찾을 수 있습니다. 기본값은 100%와 일반 굵기입니다.

메인·비교·독립 메인 바둑판에 적용됩니다. 큰 좌표가 가장자리의 돌과 겹치지 않도록 여백도 함께 늘어나므로 같은 창 크기에서는 격자가 조금 작아집니다. 좌표를 숨기면 확대용 여백도 사라집니다. 좌표 표시 여부와 숫자·문자 형식은 기존 설정을 따릅니다.

기본 테마는 일반 설정에, 이름이 있는 테마는 해당 테마에 저장합니다. 좌표 설정이 없는 기존 테마는 일반 설정을 따릅니다. 작은 서브 바둑판의 좌표 비표시와, 외부 바둑판 격자에 맞춰 표시하는 투명 오버레이의 크기는 유지됩니다.

### 분석 출처와 재평가

전체 대국 정밀 분석의 **기존 분석**에서 **저장된 결과 활용** 또는 **현재 엔진으로 다시 평가**를 선택할 수 있습니다. 기본값은 저장된 결과 활용이며, 필요한 탐색 횟수와 결과 조건을 만족하는 기존 분석을 재사용합니다. 현재 엔진으로 다시 평가를 선택하면 분석 대상 국면을 다시 계산합니다. 이전 결과는 새 결과가 채택될 때까지 표시되며, 중지해도 아직 새 결과를 받지 못한 국면의 기존 분석은 남습니다.

창의 **현재 국면의 분석 출처**에서 평가·후보와 소유권 지도의 엔진, 모델, 알려진 분석 조건을 각각 확인할 수 있습니다. 예전 SGF처럼 출처 정보가 없는 분석도 **출처 미확인**으로 보존합니다. 일부 정보만 알려진 경우 나머지는 미확인으로 표시하며, 로컬 모델 파일의 SHA-256은 엔진이 실제로 그 파일을 불러왔다는 보증을 뜻하지 않습니다. [출처 정보의 의미, SGF 호환성과 검증 방법](docs/ANALYSIS_PROVENANCE.md)을 참고하세요.

### 분석 허용·제외와 탐색 트리 유지

새 설정의 허용·제외 범위는 **첫 수만 제한**입니다. 기존 설정에서 **전체 수순에 제한 적용**을 선택했다면 그 값을 보존하므로, 탐색을 재사용하려면 제한 도구의 범위를 **첫 수에만 제한 적용**으로 바꾸세요.

바둑판을 우클릭하면 **이 수만 분석 / 분석 허용 수 추가 / 분석 허용 수 해제 / 이 수 분석 제외 / 분석 제한 모두 해제**를 사용할 수 있습니다.

| 엔진·작업 조건 | 동작 |
|---|---|
| **KG-next 패치 엔진**, 같은 국면, 첫 수만 제한 | 기존 하위 탐색을 남긴 채 허용·제외 목록을 바꿉니다. 제외한 수를 다시 허용하면 그 수의 기존 탐색도 재사용합니다. |
| 이후 수순까지 제한하거나, 그런 제한을 해제 | 하위 국면의 평가 조건이 달라지므로 탐색을 초기화합니다. |
| 확장 기능이 없는 일반 KataGo·다른 엔진 | 기존 프로토콜을 사용합니다. 엔진 내부의 제한 변경에 따른 재탐색은 유지됩니다. |
| 어느 엔진이든 다른 국면에 저장된 분석 | 현재 국면의 제한 변경만으로 기보 전체의 분석을 초기화하지 않습니다. |

Windows CUDA12·CUDA13 패키지는 [22nsuk/KataGo](https://github.com/22nsuk/KataGo)의 탐색 재사용 확장을 포함한 엔진을 사용합니다. 다른 백엔드와 사용자가 직접 지정한 엔진의 지원 여부는 실제 기능 협상으로 확인합니다. [엔진 빌드·검증 절차](engine/README.md)와 우클릭 메뉴의 도움말에서 현재 엔진의 지원 여부를 확인할 수 있습니다.

엔진은 `list_commands`에서 `kg-reuse-root-tree`를 제공하고 `kata-analyze ... reuseRootTree true`를 처리해야 합니다. 이름이나 버전 문자열만 보고 지원한다고 판단하지 않습니다. 이 기능은 표시에 이전 방문 수를 덧붙이는 방식이나, 강제 제외를 약한 집중 탐색으로 대체하는 방식이 아닙니다. 필터를 바꾸면 유효 후보와 루트의 집수·승률은 달라질 수 있습니다.

## KataGo 실행 파일과 모델

Leela(0.11.0 포함), Leela Zero/leelaz, SAI 및 Pachi 엔진 지원은 종료되었습니다. 엔진이 시작 시 해당 이름을 응답하면 연결을 종료하고 지원 종료를 안내하며 자동 재시작하지 않습니다. 주 엔진·비교 엔진·미리 불러오기·엔진 대국에 같은 정책을 적용합니다. 기존 엔진 설정과 저장된 SGF 분석은 보존하므로 설정에서 KataGo 또는 다른 지원 엔진을 선택해 주세요. Sayuri 등 다른 엔진의 공용 GTP 경로는 유지합니다.

실행 파일은 탐색을 수행하는 **엔진**, `.bin` 또는 `.bin.gz`는 평가에 사용하는 **신경망 모델**입니다. 서로 다른 항목입니다.

| 항목 | 기준값 |
|---|---|
| 기존 13개 자산의 엔진 소스 버전 | **KataGo v1.18.2** |
| 기존 13개 자산의 고정 엔진 소스 커밋 | `47aadc08518b3e121f22539796c911002f699584` |
| Windows CUDA12·CUDA13 엔진 소스 | [22nsuk/KataGo](https://github.com/22nsuk/KataGo)의 **KataGo v1.19.0**, 자산별 커밋·릴리스·해시는 [자산 목록](src/main/resources/katago-assets.json)에 고정 |
| 지정 모델의 압축 전 파일명 | **`kata1-tf3-b11c768-s12652M-d6659M.bin`** |
| 공식 다운로드·패키지 형식 | `kata1-tf3-b11c768-s12652M-d6659M.bin.gz` |
| 압축 파일 크기 | `262042114` 바이트(약 250 MiB) |
| 압축 파일 SHA-256 | `cd572caa3b23b68dc3c13ca516642855e600e8c43679b30c3a791db6e31be6a5` |
| 압축 해제 후 크기 | `281905898` 바이트 |
| 압축 해제 후 SHA-256 | `aef473a36f0fe8caec3e1ae130a19eecef88673db1bb1bf668e729426099bcf1` |

다운로드·패키징의 기준은 [자산 목록](src/main/resources/katago-assets.json)입니다. 공식 `.bin.gz`를 받아 압축 전 내용까지 확인한 [검증 기록](docs/KG_MODEL_VERIFICATION.json)을 포함합니다. KataGo는 gzip 모델을 직접 읽으므로 불필요한 압축 해제는 하지 않습니다. 패키지 내부의 `weights/default.bin.gz`는 기존 실행 설정과의 호환을 위한 별칭이며, 다른 모델을 뜻하지 않습니다.

Windows CUDA12·CUDA13 두 자산만 검증한 포크 엔진 릴리스로 연결합니다. 나머지 13개 자산의 기존 출처와 해시는 유지합니다. **앱 업데이트, 엔진 교체, 모델 교체는 별도 작업**이며 사용자가 직접 지정한 엔진과 모델을 자동으로 덮어쓰지 않습니다.

Windows NVIDIA의 기본 패키지는 **CUDA 12.8 / cuDNN 9.8.0.87**이며 **CUDA 13.2 / cuDNN 9.24.0.43** 선택 패키지도 제공합니다. 프로필별 필수 DLL·manifest와 실제 추론 호환성을 검사하며 CUDA12와 CUDA13을 혼용하지 않습니다. [런타임 및 패키징 안내](engine/README.md)를 참고하세요.

GPU 백엔드는 장치·드라이버·런타임에 맞춰 선택하세요. 같은 모델을 사용해 응답성과 전체 기보 처리량을 직접 비교하는 것이 좋습니다. 이전 모델의 RTX 3070 측정값을 새 모델의 성능으로 재사용하지 않습니다.

## 실행과 설정

### 릴리스 패키지

KG-next 릴리스에서 운영체제와 백엔드에 맞는 패키지를 선택합니다. 엔진이 없는 패키지나 직접 빌드한 앱은 엔진 실행 파일, 모델, 설정 파일을 별도로 지정해야 합니다. 모든 패키지가 KG-next 패치 엔진을 포함한다고 가정하지 마세요.

**Intel Mac용 패키지는 제공하지 않습니다.** macOS 패키지는 Apple Silicon(M 시리즈)용 `macos-arm64-metal.dmg`만 만들며, Intel(x86_64) Mac용 `mac-intel.with-katago.dmg`는 빌드하거나 릴리스에 올리지 않습니다. CI에 Intel Mac 검사가 없고, 릴리스 빌드에 쓰던 GitHub의 Intel macOS 러너도 2027년에 퇴역하기 때문입니다. Intel Mac에서는 아래 **소스 빌드** 절차로 JAR를 실행할 수 있지만 KG-next는 이 환경을 검증하지 않으며, 앱 내 웹 브라우저용 런타임도 제공하지 않습니다. Intel Mac용 KataGo 엔진도 제공하지 않습니다. 소스 빌드에서 엔진을 준비하는 `scripts/prepare_bundled_katago.sh`는 Intel Mac(Rosetta 셸 포함)에서 엔진을 받지 않고 안내를 출력한 뒤 멈추며, 앱의 KataGo 자동 설정도 엔진을 찾지 못하면 이 환경을 지원하지 않는다고 안내합니다. 직접 빌드하거나 설치한 KataGo를 **기존 KataGo 선택**으로 지정하세요. 이미 설치된 엔진과 저장한 엔진 설정은 그대로 동작합니다. 원본 LizzieYzy Next의 Intel Mac DMG에는 KG-next의 변경이 들어 있지 않습니다.

Windows 설치 제품명은 `KG-next`이며 NVIDIA·OpenCL 등 변형에는 백엔드 이름이 붙습니다. 원본 제품을 업그레이드 대상으로 오인하지 않도록 설치 식별자를 분리합니다. macOS 앱 이름도 `KG-next.app`입니다. 내부 Java 패키지명과 기존 SGF 분석 속성은 기보 호환성을 위해 유지합니다.

앱 내 웹 브라우저는 **JCEF 152.0.6 / Chromium 152.0.7977.83**을 사용하며, Windows 10 이상 또는 macOS 13 이상이 필요합니다. Windows·macOS 전체 패키지에는 운영체제와 CPU에 맞는 브라우저 런타임을 포함합니다. 지원 기준은 [CEF 플랫폼 표](https://github.com/chromiumembedded/cef/blob/master/docs/branches_and_building.md)와 [의존성 안내](docs/DEPENDENCY_UPGRADE.md)를 참고하세요.

**기존 JCEF 127 패키지에서 전환할 때는 새 전체 패키지를 사용하세요.** `windows-x64-app-update.zip`은 앱 JAR와 실행 설정만 갱신하고 JCEF를 교체하지 않으므로 이 전환에 사용할 수 없습니다. 앱과 같은 JCEF 버전의 런타임이 이미 설치된 경우에만 소형 업데이트를 사용하세요. JAR만 바꾸거나 구 런타임과 섞으면 앱 내 웹 브라우저를 열 수 없습니다. KG-next는 누락된 브라우저 런타임을 자동으로 내려받지 않습니다.

Windows 전체 패키지에는 **ReadBoard 3.2.0**과 한국어 화면·.NET 실행 환경을 포함합니다. ReadBoard는 **Windows 10 1809(빌드 17763) 이상 또는 Windows 11**, **Microsoft Edge WebView2 Evergreen Runtime 123.0.2420.47 이상**이 필요합니다. WebView2는 시스템에 별도로 설치하는 런타임입니다. 없거나 버전이 낮으면 ReadBoard에서 공식 다운로드와 다시 시도를 안내합니다. 오프라인 PC는 미리 [Microsoft 공식 페이지](https://developer.microsoft.com/microsoft-edge/webview2/#download)의 **Evergreen Standalone Installer(x64)**로 설치하세요. [공식 3.2.0 변경 사항](https://github.com/qiyi71w/readboard/releases/tag/v3.2.0)에는 브라우저 보드 캡처 개선과 미니 모드가 포함됩니다.

`windows-x64-app-update.zip`은 기존 ReadBoard를 교체하지 않습니다. **3.0.6에서 전환할 때는 새 전체 패키지를 사용하세요.** 3.0.6의 자체 업데이터는 새 WebView2 패키지를 자동 설치하지 못해 수동 다운로드로 연결합니다. KG-next와 ReadBoard를 모두 종료한 뒤, 기존 `app/readboard/`(구형 배치는 `readboard/`)에 있는 `config.readboard.json`, `config_readboard.txt`, `config_readboard_others.txt` 중 존재하는 파일을 백업하고 새 패키지의 `app/readboard/`에 복원하세요. 설정 형식 변환은 새 ReadBoard가 담당합니다. WebView2 패키지의 호스트 설치를 지원하는 버전부터는 KG-next가 종료 확인 후 이 세 설정 파일을 보존하여 업데이트합니다.

### 소스 빌드

JDK 17 이상이 필요하며, 저장소의 CI는 JDK 21 환경도 사용합니다. Maven은 따로 설치하지 않습니다. 저장소의 Maven Wrapper(`./mvnw`, Windows PowerShell에서는 `.\mvnw.cmd`)가 `.mvn/wrapper/maven-wrapper.properties`에 고정된 Maven을 처음 실행할 때 내려받아 SHA-256을 확인하며, CI와 릴리스 빌드도 같은 버전을 씁니다. Linux·macOS에서는 `unzip`이 필요합니다.

```sh
git clone https://github.com/22nsuk/KG-next.git
cd KG-next
./mvnw -B verify
java -jar target/lizzie-yzy2.5.3-shaded.jar
```

JAR의 기존 파일명과 `featurecat.lizzie` 진입점은 빌드·플러그인 호환을 위해 유지하며, 실제 앱 표시 이름은 KG-next입니다. 운영체제 패키징은 `scripts/package_windows_exe.sh`, `scripts/package_macos_dmg.sh` 및 [개발 문서](docs/DEVELOPMENT.md)를 참고하세요. 원본의 릴리스 자격 증명·서명 키가 포크에 자동으로 이전되지는 않습니다.

### 설정 파일 읽기와 복구

작업 폴더의 `config.txt`는 앱·엔진 설정, `persist`는 창 위치 등 실행 상태, `save/save`는 저장 목록의 설정을 보관합니다. 파일이 실제로 없는 경우에만 기본 파일을 만듭니다. 기존 파일을 권한 문제나 입출력 오류로 읽지 못하면 원본을 유지하고 시작을 중단합니다. 파일과 작업 폴더의 접근 권한 또는 저장 장치 상태를 확인한 뒤 다시 실행하세요.

JSON 내용이 손상된 파일은 같은 폴더에 `파일명.unreadable-backup`으로 원본을 보관한 뒤 복구합니다. 같은 이름의 백업이 있으면 `.1`, `.2`처럼 번호를 붙여 이전 백업도 보존합니다. 백업에 실패하면 원본을 교체하지 않습니다. `persist`는 시작 시 원본을 그대로 두고 메모리에서 기본값을 사용하며, 이후 정상 저장 전에 보관된 백업으로 원래 내용을 확인할 수 있습니다.

Windows에서 이전 설치의 설정을 가져오는 중 현재 설정을 읽지 못한 경우에도 선택한 작업 폴더를 유지합니다. 읽기 오류를 이유로 다른 폴더의 설정이나 기본 설정으로 전환하지 않습니다.

### 한국어와 글꼴

언어 설정에서 한국어를 선택합니다. 기본 UI 글꼴은 설치된 한글 지원 글꼴 중 맑은 고딕, Apple SD Gothic Neo, Noto Sans CJK KR / Noto Sans KR, Source Han Sans K, 나눔고딕 등을 순서대로 확인합니다. Windows 전용 글꼴이 없는 운영체제에서도 다른 글꼴로 대체하며, 사용자가 지정한 한글 표시 가능한 글꼴은 유지합니다.

운영체제에 한글 글꼴이 전혀 없으면 앱이 없는 글꼴을 생성할 수는 없습니다. 운영체제의 글꼴 관리 기능으로 한글 글꼴을 설치한 뒤 앱을 다시 실행하세요. 이 변경은 외부 글꼴을 무단 배포하거나 자동 다운로드하지 않습니다.

## 검증

```sh
# Java 단위·통합 검사 및 패키지 빌드
./mvnw -B -Djava.awt.headless=true verify

# 텍스트 줄바꿈과 모델·README 일치 검사
python3 scripts/check_line_endings.py
python3 scripts/validate_kg_metadata.py

# 실제 엔진의 첫 수 제한 재사용 회귀 검사
python3 /path/to/KataGo/python/probe_kg_root_reuse.py --engine /path/to/katago \
  --model /path/to/test-model.bin.gz --output /tmp/kg-root-reuse-proof
```

Java의 헤드리스 테스트, 실제 CPU 엔진 테스트, Windows GPU 테스트, 설치 패키지 테스트는 서로 다른 검증입니다. 특히 CPU에서 탐색을 보존했다고 해서 Windows CUDA/TensorRT 실행·성능까지 검증한 것은 아닙니다. 자세한 변경·검증·남은 조건은 PR과 [엔진 문서](engine/README.md)에 기록합니다.

## 문서와 원본

[개발](docs/DEVELOPMENT.md) · [SSH 연결과 비밀번호](docs/SSH_KO.md) · [배포 체크리스트](docs/RELEASE_CHECKLIST.md) · [변경 이력](CHANGELOG.md) · [기여](CONTRIBUTING.md)

다른 언어의 README와 원본의 이전 검증 기록은 기능 참고 자료입니다. KG-next의 현재 모델·엔진 조건 및 배포 상태는 이 기본 문서와 자산 목록을 기준으로 합니다.

KG-next는 [LizzieYzy Next](https://github.com/wimi321/lizzieyzy-next), LizzieYzy 및 Lizzie의 작업을 이어갑니다. 바둑 엔진은 [KataGo](https://github.com/lightvector/KataGo)입니다. 원본 저작권 고지와 `LICENSE.txt`를 보존하며, 엔진 패치의 원본 라이선스도 [engine/README.md](engine/README.md)에 명시합니다.
