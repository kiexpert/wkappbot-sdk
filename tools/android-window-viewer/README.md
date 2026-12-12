# WKAppBot Android 창 보기 (PC 실험판)

이 도구는 모바일 화면을 PC에서 다시 그리는 대신 **폰의 실제 창 이미지**와
**접근성 버튼 목록**을 나란히 보여줍니다. PC 쪽에서 버튼을 직접 선택해야
동작하며, 좌표 클릭이나 포커스 전환으로 대체하지 않습니다.

- 선행 조건: [#795](https://github.com/kiexpert/wkappbot-sdk/pull/795)의 창 MCP 도구를 포함한
  Android 14 이상 WKAppBot, 접근성 서비스 및 소유자가 허용한 **MCP 창 캡처**.
  다른 PC에서 쓸 때는 이미 연결한 MCP 주소를 사용합니다.
- Python 3.10+와 Tk가 포함된 Python을 씁니다. 토큰은 로컬 환경 변수
  `WKAPPBOT_MCP_TOKEN`로 전달하며 소스나 채팅에 넣지 않습니다.
- 예: `python viewer.py --endpoint http://127.0.0.1:8765/mcp` (PC에 해당 MCP 포트가 이미 전달된 경우).
- 창을 선택한 뒤 수동으로 새로고침하거나 2초마다 미리보기를 가져올 수 있습니다.
  버튼 조작은 패키지/디스플레이/창/뷰 ID와 표시 이름을 다시 확인합니다.
  화면과 버튼 정보는 PC에 파일로 저장하지 않습니다.
- `python -m unittest -v`로 로컬 모의 MCP 서버 검증을 실행합니다.

브라우저로 쓰려면 `python browser_viewer.py --endpoint http://127.0.0.1:8765/mcp`을
실행하세요. PC의 루프백 주소에만 열리며, 휴대폰 연결 토큰은 브라우저로 전달되지
않습니다. 별도 탭 또는 브라우저의 새 창으로 사용할 수 있습니다.

지금은 **저속 미리보기와 접근성 버튼 조작**입니다. Windows Phone Link처럼
동영상을 부드럽게 보여주는 다음 단계는 캡처 때마다 사용자가 고른
[Android 앱 공유 세션](https://developer.android.com/media/grow/media-projection)을
통해 별도 영상 스트림을 보내는 방식입니다. 접근성 트리는 영상 대신 쓰는 데이터가
아닙니다. Android가 숨긴 창이나 보호 화면을 우회하지 않으며, Windows 및 삼성
실기기 조합에서의 종단 검증은 별개입니다.
