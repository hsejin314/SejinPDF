# SejinPDF

갤럭시 S23 Ultra / S23 FE용으로 만든 가벼운 Android PDF 뷰어예요. Android에 내장된
`PdfRenderer`를 써서 별도의 PDF 라이브러리 없이 동작해요.

## 기능

- **보기**: 세로로 이어지는 페이지, 핀치 줌(최대 6배), 두 번 탭해서 확대/축소, 관성 스크롤.
  확대하면 화면에 보이는 부분만 고해상도로 다시 그려서 글자가 선명해요.
- **페이지 이동**: 아래쪽 슬라이더, 페이지 번호 입력, 썸네일 목록
- **다크 모드**: 앱 테마(시스템/라이트/다크), 페이지 색을 반전하는 야간 모드
- **최근 파일**: 최근에 연 파일 목록과 첫 페이지 미리보기, 마지막으로 읽던 페이지 기억
- 내 파일 앱이나 다른 앱에서 PDF를 **SejinPDF로 열기**
- 화면을 탭하면 툴바가 숨겨지는 전체 화면 읽기 모드

## 설치 (휴대폰에서)

1. `main`이 아닌 브랜치를 포함해 모든 push마다 GitHub Actions가 APK를 빌드해요.
2. 휴대폰 브라우저에서 GitHub에 로그인한 뒤
   [최신 릴리스](https://github.com/hsejin314/SejinPDF/releases/latest)를 열고
   `SejinPDF.apk`를 받으세요.
3. 받은 파일을 열고, 브라우저에 **출처를 알 수 없는 앱 설치**를 허용하면 설치돼요.
   다음 빌드부터는 같은 방법으로 덮어서 설치하면 업데이트돼요.

## 직접 빌드

JDK 17과 Android SDK(API 35)가 필요해요.

```sh
./gradlew assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

APK는 저장소에 있는 `app/debug.keystore`(비밀번호 `android`)로 서명돼요. 빌드마다 같은
키를 써서 업데이트 설치가 가능하도록 하려는 것이니, 공개 배포용으로는 별도의 키를 쓰세요.
