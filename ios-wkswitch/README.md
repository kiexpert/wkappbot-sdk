# WKAppBot: iPhone용 외부 스위치 시제품

스위치 두 개를 iPhone에 **Bluetooth HID 키보드**로 연결합니다. 조작은 보드와 iPhone의 스위치 제어가 맡고, SwiftUI 앱은 번호 키를 바꿀 때만 씁니다. 인터넷, 서버, 화면 읽기, 계정이 필요 없습니다. 실제 iPhone에서 이 보드의 스위치를 등록할 수 있는지는 아직 검증하지 않았습니다.

## 준비

- Adafruit Feather nRF52840 Express, 순간 누름 스위치 3개. D5 = A, D6 = B, D9 = 설정. 각 핀은 스위치로 GND에 연결합니다. 내부 풀업을 쓰므로 외부 전압을 넣지 마세요. A/B는 큰 외부 스위치로 연결하고, 설정 버튼은 보드 쪽에 둡니다.
- Arduino CLI에 Adafruit 보드 인덱스(https://adafruit.github.io/arduino-board-index/package_adafruit_index.json)를 추가한 다음 `adafruit:nrf52@1.7.0` 설치. `arduino-cli compile --fqbn adafruit:nrf52:feather52840 firmware/WKSwitch`로 컴파일합니다. USB 포트를 직접 확인해서 원하는 보드에만 업로드하세요.
- 설정 앱: macOS의 Xcode와 XcodeGen을 사용합니다. `cd ios && xcodegen generate && open WKSwitch.xcodeproj`. 실기 설치에만 본인 개발 팀 서명이 필요합니다. 앱 없이 기본 키 1/2를 사용할 수 있습니다.

## iPhone 첫 연결

1. iPhone **설정 → Bluetooth**에서 `WKAppBot`를 페어링합니다.
2. **설정 → 손쉬운 사용 → 스위치 제어 → 스위치 → 새로운 스위치 추가 → 외장**에서 A/B를 눌러 각각 **다음 항목으로 이동**, **항목 선택**에 등록합니다. 수동 스캔을 선택해 테스트하세요. 메뉴 번역은 iOS 버전에 따라 조금 다를 수 있습니다. [Apple 설정 안내](https://support.apple.com/en-gb/guide/iphone/iph400b2f114/27/ios/27)
3. 번호 키를 바꾸려면 앱에서 장치를 연결하고 다른 숫자 두 개를 선택합니다. 보드의 D9 설정 버튼을 누른 채 **장치에 저장**을 누릅니다. 장치에서 새 값을 읽은 뒤에만 앱이 성공을 표시합니다. 번호 키를 바꿨다면 iPhone의 외장 스위치 등록도 바꿔 주세요.
4. 스위치 제어가 꺼져 있으면 키보드가 일반 숫자를 입력할 수 있습니다. 민감한 화면에서 시험하지 말고, 설정을 끝낼 때까지는 빈 메모나 테스트 화면을 사용하세요. 처음 켜기 전에 스위치 제어를 끌 수 있는 별도 방법을 마련하세요(예: 손쉬운 사용 단축키).

## 프로토콜과 제한

- 설정 서비스 `B535690F-4EBD-49B3-A3E5-813B81011100`: 끝 네 자리 `1101`은 저장 상태 읽기, `1102`는 응답이 있는 쓰기. 3바이트 `[버전 1, A의 HID 키 코드, B의 HID 키 코드]`. 지원 범위는 숫자 1..9, 0에 대응하는 `0x1e...0x27`, 중복 금지.
- 설정은 암호화된 페어링 연결과 물리적 설정 버튼이 모두 필요하며, 성공한 값은 장치 플래시에 보관합니다. BLE Just Works는 상대 신원에 대한 MITM 방어를 제공하지 않으므로 페어링은 신뢰하는 공간에서만 하세요. 이 버전은 데모용이며 제품 수준의 페어링 제한 기능은 포함하지 않습니다.
- 입력은 한 번 눌렀을 때 한 번 전송하고, 재연결 시 이미 눌린 버튼은 보내지 않습니다. 설정 버튼을 누르는 동안 입력을 억제합니다. 연속 입력/길게 누르기 설정, 배터리 최적화, 접근성 사용자 실기 평가는 후속입니다.

## 검증

`c++ -std=c++11 tests/switch_logic.cpp -o /tmp/wkswitch && /tmp/wkswitch`로 디바운스, 재연결 억제, 프로토콜 검사를 실행합니다. CI는 가능한 3바이트 설정 프레임 전체와 가짜 BLE/플래시로 실제 펌웨어의 입력·저장 경로(1만 회 입력, 재연결, 설정 거부 및 저장 고장)를 검사합니다. 또한 Swift 모델 테스트, iPhone 시뮬레이터 빌드·실행, Feather 펌웨어 컴파일을 수행합니다. Linux에서 Feather 바이너리 패키징에는 [Adafruit nrfutil](https://github.com/adafruit/Adafruit_nRF52_nrfutil)이 필요합니다. 실제 Bluetooth/HID, 플래시 재부팅 유지, VoiceOver 탐색, Switch Control 동작은 Feather 보드와 실제 iPhone에서 별도로 검증해야 합니다.

### GitHub Actions iPhone QA

macOS 러너의 iPhone 시뮬레이터에서 XCUITest가 실제 설정 앱을 눌러 검증합니다. 테스트용 장치는 Debug 시뮬레이터에서 명시적으로 켰을 때만 사용합니다. 연결과 저장 응답은 모의 장치이지만, 입력 유효성 검사·설정 읽기 확인·사용자 상태 표시에는 앱의 공통 코드를 사용합니다. 설정을 파일에 원자적으로 쓰고 앱을 완전히 종료한 후 다시 읽습니다. 중복 키, 저장 거절, 저장 중 연결 끊김, 손상 응답, Bluetooth 꺼짐, 장치 없음도 확인합니다. 결과는 Actions의 `wkappbot-ios-qa-results`에 남습니다. 실제 BLE 페어링/HID, 보드의 전원 재시작과 플래시, Apple Switch Control 및 VoiceOver는 이 테스트의 검증 범위가 아닙니다.

복합 회귀 테스트 한 건은 같은 세션에서 저장 거절, 커밋 전 연결 끊김, 커밋 후 확인 응답 유실을 순서대로 주입합니다. 재연결로 실제 저장값을 읽어 성공 여부를 판단하고, 앱 재실행 뒤 최종 설정을 확인합니다. 스케치 측에서는 저장 실패 직후 보드를 다시 초기화하고, 스위치를 누른 채 재연결했을 때 이전 설정이 유지되고 새 입력이 발생하지 않는지 테스트합니다(가짜 BLE·플래시).

### iPhone 파일과 손쉬운 사용

설정 화면 아래의 **WKAppBot 파일**에서 시스템 파일 선택기를 통해 파일 한 개 또는 폴더를 선택합니다. 선택한 폴더에서는 하위 폴더와 일반 파일을 열 수 있습니다. UTF-8 텍스트는 미리 볼 수 있고, 지원 범위 내 파일은 시스템 파일 앱에서 복사본으로 저장합니다. 이 버전의 제한은 파일당 4 MiB, 폴더 화면당 500개입니다. 원본 수정·삭제, 백그라운드 접근, 서버 업로드는 하지 않습니다. 접근 권한은 세션 동안만 쓰며 **접근 해제**나 화면 닫기로 버립니다. iCloud나 다른 파일 제공자의 동작은 실기에서 추가 검증이 필요합니다.

SwiftUI 설정·파일 화면은 VoiceOver용 버튼 설명과 상태 안내를 제공합니다. 다른 앱의 화면 읽기/접근성 트리나 내부 파일에 WKAppBot이 직접 접근하는 기능은 없으며, 앱 바깥 조작은 기존 BLE 스위치와 iOS의 스위치 제어가 맡습니다. 시뮬레이터 파일 UI 테스트는 앱이 만든 테스트 폴더를 사용하므로 실제 외부 파일 제공자의 권한 부여를 검증하지 않습니다.

### Device Bridge compatibility milestone

The simulator workflow also compiles a Foundation-only MCP frame codec and runs
an isolated, two-seat synthetic exchange. It checks `initialize`, `ping`, empty
`tools/list`, a wrong-seat refusal, and request byte limits. The codec opens no
socket, stores no credential, and exposes no phone-control or document tools.

The existing Android production bridge still has a single fixed device socket:
opening another authenticated socket replaces that phone. Before enabling iPhone
there, route credentials and sockets by device, bind the OAuth grant and each
request to that device, then prove Android and iPhone can remain online
simultaneously. Keep credentials in Keychain, keep explicit owner authorization,
and never permit iOS background operation or Files access on the strength of a
successful handshake alone.
