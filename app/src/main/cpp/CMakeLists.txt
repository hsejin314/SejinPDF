cmake_minimum_required(VERSION 3.22.1)
project(sejinpdf CXX)

# PDFium prebuilt by https://github.com/bblanchon/pdfium-binaries; app/build.gradle.kts
# downloads it into PDFIUM_ROOT/<abi>.
set(PDFIUM_DIR "${PDFIUM_ROOT}/${ANDROID_ABI}")

add_library(pdfium SHARED IMPORTED)
set_target_properties(pdfium PROPERTIES IMPORTED_LOCATION "${PDFIUM_DIR}/lib/libpdfium.so")

add_library(sejinpdf SHARED pdfium_jni.cpp)
target_compile_features(sejinpdf PRIVATE cxx_std_17)
target_compile_options(sejinpdf PRIVATE -Wall -Wextra)
target_include_directories(sejinpdf PRIVATE "${PDFIUM_DIR}/include")
target_link_libraries(sejinpdf pdfium)
