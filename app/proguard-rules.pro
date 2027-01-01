# Keep essential classes for reflection/serialization if needed later
-keepattributes *Annotation*

# PDFBox-Android: JPX(JPEG 2000) 이미지 디코더는 선택 의존성(com.gemalto.jp2:jp2-android)이라
# 앱에 넣지 않는다. PDFBox의 JPXFilter가 참조만 하므로 R8 누락 오류를 경고로 낮춘다.
# (JPEG 2000 이미지가 든 PDF는 그 이미지만 건너뛰고 나머지 페이지는 그대로 보인다.)
-dontwarn com.gemalto.jp2.**
