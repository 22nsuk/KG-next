# 설치 가이드

이 문서는 `KG-next` 를 최대한 빨리 설치해서 사용하고 싶은 사용자를 위한 안내입니다.

## 먼저 결론

이 가이드는 지금도 유지보수 중인 `KG-next` 용입니다. 많은 사용자가 찾는 `lizzieyzy 유지보수판 / 대체판` 이라고 보면 됩니다.

1. Windows 용 `KataGo 복기 프로그램` 무설치 패키지를 찾는다면 먼저 `windows-x64-opencl-portable.zip` 을 선택하면 됩니다.
2. `아직 쓸 수 있는 lizzieyzy 유지보수판` 을 찾고 있다면 이 프로젝트를 우선 보면 됩니다.
3. `Fox 닉네임` 을 입력해 기보를 가져오고 바로 복기하는 흐름을 이미 지원합니다.
4. 추천 통합 패키지에는 KataGo 와 기본 가중치가 이미 포함되어 있습니다.

## 먼저 기억할 것

1. 대부분의 Windows 사용자는 `windows-x64-opencl-portable.zip` 를 선택하면 됩니다.
2. NVIDIA 그래픽카드가 있고 더 빠른 분석을 원하면 `windows-x64-nvidia-cuda12-portable.zip` 를 선택할 수 있습니다.
3. 엔진 포함 패키지(`cpu`, `opencl`, `nvidia-cuda12` 등)는 KataGo 와 기본 가중치를 포함합니다.
4. Fox 기보를 가져올 때는 이제 **Fox 닉네임** 을 입력합니다.

## 무엇을 다운로드하나요

| 환경 | 추천 패키지 |
| --- | --- |
| Windows x64 | `KG-next-<date>.<N>-windows-x64-opencl-portable.zip` |
| Windows x64, OpenCL 설치형 | `KG-next-<date>.<N>-windows-x64-opencl-installer.exe` |
| Windows x64, CPU 대안 | `KG-next-<date>.<N>-windows-x64-cpu-portable.zip` |
| Windows x64, CPU 대안 설치형 | `KG-next-<date>.<N>-windows-x64-cpu-installer.exe` |
| Windows x64, NVIDIA GPU, 더 빠른 분석 | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-portable.zip` |
| Windows x64, NVIDIA GPU, 설치형 | `KG-next-<date>.<N>-windows-x64-nvidia-cuda12-installer.exe` |
| Windows x64, 직접 엔진 설정 | `KG-next-<date>.<N>-windows-x64-without-engine-portable.zip` |
| Windows x64, 내 엔진 사용 + 설치형 | `KG-next-<date>.<N>-windows-x64-without-engine-installer.exe` |
| macOS Apple Silicon | `KG-next-<date>.<N>-macos-arm64-metal.dmg` |
| Linux x64 | `KG-next-<date>.<N>-linux-x64-cpu.zip` |

## Windows

1. 먼저 `windows-x64-opencl-portable.zip` 를 다운로드합니다.
2. 압축을 풀고 `KG-next OpenCL.exe` 를 실행합니다.
3. 설치형 흐름이 필요하면 `windows-x64-opencl-installer.exe` 를 선택할 수 있습니다.

일반 Windows 패키지도 `KataGo Auto Setup` 에서 `Smart Optimize` 를 한 번 실행하면 더 잘 맞는 스레드 수를 자동으로 저장할 수 있습니다.

NVIDIA 그래픽카드가 있고 속도를 더 원한다면:

1. `windows-x64-nvidia-cuda12-portable.zip` 를 다운로드합니다.
2. 압축을 푼 뒤 `KG-next NVIDIA.exe` 를 실행합니다.
3. 처음 실행할 때 필요한 공식 NVIDIA 런타임을 사용자 폴더에 자동으로 준비합니다.
4. 설치형이 필요하면 `windows-x64-nvidia-cuda12-installer.exe` 를 선택할 수 있습니다.

OpenCL 이 잘 맞지 않다면 `windows-x64-cpu-portable.zip` 를 쓰고, 설치형이 필요하면 `windows-x64-cpu-installer.exe` 를 고르면 됩니다.

NVIDIA 그래픽카드인지 확실하지 않다면 일반 `windows-x64-opencl-portable.zip` 를 선택하면 됩니다.

직접 엔진을 쓰고 싶다면:

1. `windows-x64-without-engine-portable.zip` 또는 `windows-x64-without-engine-installer.exe` 를 선택합니다.
2. portable 이면 압축을 푼 뒤 `KG-next.exe` 를 실행하고, 설치형이면 설치를 완료합니다.
3. 실행 후 자신의 엔진을 설정합니다.

## macOS

1. Apple Silicon Mac 인지 확인합니다. Intel Mac 용 패키지는 제공하지 않습니다([README.md](../README.md) 참고).
2. `.dmg` 를 엽니다.
3. `KG-next.app` 을 `Applications` 로 드래그합니다.
4. 처음 막히면 `시스템 설정 -> 개인정보 보호 및 보안` 에서 `그래도 열기` 를 선택합니다.

## Linux

```bash
chmod +x start-linux64.sh
./start-linux64.sh
```

## 첫 실행에서 자동으로 하는 일

- 내장 KataGo 감지
- 기본 가중치 확인
- 사용 가능한 기본 설정 작성

## 엔진 설정을 유지하며 재시작하거나 폴더 옮기기

자동 설정이나 모델 관리에서 만든 엔진 프로필은 재시작 후에도 선택한 모델, 이름, 기본 엔진 선택과 미리 불러오기 설정을 유지합니다. CUDA12와 CUDA13 프로필은 별도로 관리하며, 한쪽에 모델을 적용해도 다른 쪽 프로필을 덮어쓰지 않습니다.

무설치 패키지를 옮길 때는 `app`과 `user-data`를 포함한 폴더 전체를 함께 옮기세요. 새 위치에 같은 파일이 있으면 관리 대상 프로필의 엔진·모델·설정 파일 경로를 다시 연결합니다. 패키지 밖에 둔 파일, 직접 편집한 실행 명령, Java SSH 설정과 사용자 지정 독립 분석 명령은 그대로 유지합니다.

선택한 모델이 이전 위치와 새 위치 모두에 없거나 기존 로컬 Java 실행기에 필요한 파일이 사라진 경우에는 기존 정책에 따라 번들 리소스로 복구될 수 있습니다.

## Fox 기보 가져오기

1. 앱을 실행합니다.
2. **Fox 기보 가져오기(닉네임 검색)** 를 엽니다.
3. Fox 닉네임을 입력합니다.
4. 앱이 맞는 계정을 찾아 최근 공개 기보를 가져옵니다.

닉네임이 틀렸거나 공개 기보가 없으면 결과가 비어 있을 수 있습니다.
