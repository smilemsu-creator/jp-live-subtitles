# 일본어 → 한국어 실시간 자막 (Android TV / 크롬캐스트)

TVer 등 어떤 앱을 틀어도, 그 위에 한국어 자막을 띄우는 앱.
기기 안에서 소리를 받아(재생음 캡처) → 일본어 인식(sherpa-onnx) → 한국어 번역(ML Kit 또는 구글 무료) → 자막 표시.

## 설치 (크롬캐스트)
1. 크롬캐스트에 **Downloader** 앱 설치 (Play 스토어)
2. 설정 → 앱 → 보안 및 제한 → 출처를 알 수 없는 앱 → Downloader 허용
3. Downloader 주소창에 입력:
   `github.com/smilemsu-creator/jp-live-subtitles/releases/latest/download/jpsub.apk`
4. 설치 후 이후 업데이트는 앱 안의 **업데이트 확인** 버튼으로.

## 권한이 메뉴에 없을 때 (개발자 옵션 → 무선 디버깅 연결 후)
```
adb shell appops set com.minsu.jpsub SYSTEM_ALERT_WINDOW allow
adb shell appops set com.minsu.jpsub PROJECT_MEDIA allow
```
