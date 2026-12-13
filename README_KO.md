# VideoExtractor Android (다운로드 전용 APK 프로젝트)

안드로이드에서 웹페이지·유튜브·X·HLS 스트림을 최고 화질로 다운로드해 갤러리(`Movies/VideoExtractor`)에 자동 저장하는 네이티브 Kotlin APK 프로젝트입니다.

## 주요 기능
- **공유 메뉴 연동 (`ACTION_SEND`)**: 크롬, 삼성 인터넷, 유튜브, X에서 공유 버튼 → `VideoExtractor` 선택 시 바로 다운로드
- **내장 웹 스캐너**: 일반 웹사이트는 앱 안의 웹뷰에서 재생한 뒤 `[페이지 영상 감지 후 다운로드]`를 누르면 쿠키·Referer·대체 주소를 함께 추출
- **예외사항 적용**:
  - DRM(Widevine/PlayReady/FairPlay) 보호 영상 사전 감지 및 안내
  - `recordplay-v1` / `phpsite-v1` 등 짧은 토큰 주소 다운로드 시점 재해석
  - 대체 주소(`alternatives`) 최대 4개 자동 재시도

## APK 빌드 방법 (2가지 중 선택)
1. **GitHub Actions 자동 빌드 (Android Studio 설치 불필요 — 가장 간편)**
   - 이 폴더를 GitHub 새 저장소에 업로드하면 `.github/workflows/build-apk.yml`이 자동 실행됩니다.
   - GitHub 저장소 → **Actions** 탭 → **Build Android APK** → 맨 아래 **Artifacts**에서 `VideoExtractor-Android-APK` (`app-debug.apk`)를 내려받아 폰에 설치하세요.
2. **Android Studio 로컬 빌드**
   - Android Studio에서 이 폴더를 열고 상단 메뉴 `Build → Build Bundle(s) / APK(s) → Build APK(s)` 클릭.
