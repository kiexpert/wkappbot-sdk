# 속기·조용한 음성입력 시장 참고 (2026-12-25)

판매/서비스 여부는 공식 제품 페이지 기준. 아래는 제품 소개와 설계 비교이며 실제 구매, 설치, 이용 실측은 하지 않았다.

| 제품/프로젝트 | 확인된 방식 | WKAppBot 설계에서 배울 점 |
|---|---|---|
| [Stenograph Luminex II / NexGen](https://www.stenograph.com/luminex_ii), [CATalyst Pro](https://shop.stenograph.com/catalyst-pro/) | 사람이 여러 키를 함께 누르는 기계식 속기와 실시간 사전 변환 SW. Luminex II는 신형 NexGen 및 중고 제품 안내. CATalyst는 속기와 오디오의 시간 동기화 및 편집을 제공. | 원시 속기와 번역 문장은 서로 다른 층이라는 원칙. [TrueStroke](https://www.stenograph.com/luminex-catalyst-together)는 사전 미등재 입력을 해석할 때 키 움직임에 관한 추가 데이터를 활용한다. 우리도 속삭코드·발화 시각·후보와 검토를 연결하되 원음 보관을 전제로 하지 않는다. |
| [Open Steno/Plover](https://www.openstenoproject.org/) | 무료 오픈소스 키 조합 속기 도구. 프로젝트는 빠른 전문 속기 사례를 소개하나 자동 음성인식이나 한국어 음성 속삭임 측정 결과가 아니다. | 사전 기반 즉각 출력과 예외 보정의 구조를 참고. 사람이 학습한 고정 조합과 자동 음향 특징의 차이를 명시. |
| [TalkTech Steno SR](https://talktech.com/products/steno-sr), [Stenomask](https://talktech.com/pages/stenomask-privacy-microphones) | 입 주변을 차폐하는 전문 마이크, 외부 소음·자기 발화가 주변에 전달되는 정도를 줄이는 제조사 설명. ASR 엔진은 별도. | 하드웨어로 SNR을 높이는 해법과 일반 폰 마이크의 소프트웨어 분리 방식은 다르다. 제품 성능/한국어 정확도는 독립 검증하지 않음. |
| [Wispr Flow](https://wisprflow.ai/features), [Android](https://wisprflow.ai/android) | 제조사 안내상 한국어 포함 다국어 음성 입력, 속삭임, 교정, 앱 입력창 연동. [보안·개인정보 문서](https://docs.wisprflow.ai/articles/3467817258-security-and-compliance-faq)는 클라우드에서 음성을 처리한다고 설명. [Android 도움말](https://docs.wisprflow.ai/articles/2772472373-what-is-flow)은 인터넷 필요, 민감 입력창 제한을 명시. | 가장 근접한 소비자용 경쟁 제품. 발표된 속삭임 기능과 실제 시끄러운 한국어 ASR CER/다화자 분리 실측은 구분. 로컬 오프라인 처리와 동시 익명 화자별 속기·사용자 확인 삽입을 목표로 비교한다. 민감 입력창 보호는 유지. |

연구 참고: [Gaddy & Klein, Digital Voicing of Silent Speech, 2020](https://arxiv.org/abs/2010.02960), [An Improved Model for Voicing Silent Speech, 2021](https://arxiv.org/abs/2106.01933)은 얼굴 근전도 입력 기반 무성 발화 연구다. 일반 마이크가 없는 신호를 복원하는 기술로 해석하면 안 된다. 음성 입력 제품과 별도 센서 기반 무성 발화 연구는 구분한다.
