cmake_minimum_required(VERSION 3.22.1)
project(cloud_rdp_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Enforce 16KB page size alignment for Android 15+ (targetSdk = 35)
add_link_options("-Wl,-z,max-page-size=16384")

if(NOT DEFINED PREBUILT_ROOT)
    get_filename_component(PREBUILT_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../prebuilt" ABSOLUTE)
endif()

set(ABI_PREBUILT_DIR "${PREBUILT_ROOT}/${ANDROID_ABI}")
set(ABI_LIB_DIR "${ABI_PREBUILT_DIR}/lib")
set(ABI_INC_DIR "${ABI_PREBUILT_DIR}/include")

if(NOT EXISTS "${ABI_LIB_DIR}/libfreerdp3.so")
    message(FATAL_ERROR "Prebuilt FreeRDP 3.x libraries not found at ${ABI_LIB_DIR}. Run ./scripts/build-freerdp-android.sh first.")
endif()

# Imported prebuilt shared libraries
add_library(ossl_crypto SHARED IMPORTED)
set_target_properties(ossl_crypto PROPERTIES
    IMPORTED_LOCATION "${ABI_LIB_DIR}/libcrypto.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ABI_INC_DIR}"
)

add_library(ossl_ssl SHARED IMPORTED)
set_target_properties(ossl_ssl PROPERTIES
    IMPORTED_LOCATION "${ABI_LIB_DIR}/libssl.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ABI_INC_DIR}"
)

add_library(openh264 SHARED IMPORTED)
set_target_properties(openh264 PROPERTIES
    IMPORTED_LOCATION "${ABI_LIB_DIR}/libopenh264.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ABI_INC_DIR}"
)

add_library(winpr3 SHARED IMPORTED)
set_target_properties(winpr3 PROPERTIES
    IMPORTED_LOCATION "${ABI_LIB_DIR}/libwinpr3.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ABI_INC_DIR}/winpr3"
)

add_library(freerdp3 SHARED IMPORTED)
set_target_properties(freerdp3 PROPERTIES
    IMPORTED_LOCATION "${ABI_LIB_DIR}/libfreerdp3.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ABI_INC_DIR}/freerdp3;${ABI_INC_DIR}/winpr3"
)

add_library(freerdp_client3 SHARED IMPORTED)
set_target_properties(freerdp_client3 PROPERTIES
    IMPORTED_LOCATION "${ABI_LIB_DIR}/libfreerdp-client3.so"
    INTERFACE_INCLUDE_DIRECTORIES "${ABI_INC_DIR}/freerdp3;${ABI_INC_DIR}/winpr3"
)

add_library(rdp-native SHARED
    rdp_jni_bridge.cpp
    rdp_session.cpp
    h264_hw_decoder.cpp
    rdp_cliprdr.cpp
)

find_library(android-lib android REQUIRED)
find_library(mediandk-lib mediandk REQUIRED)
find_library(glesv2-lib GLESv2 REQUIRED)
find_library(egl-lib EGL REQUIRED)
find_library(jnigraphics-lib jnigraphics REQUIRED)
find_library(log-lib log REQUIRED)

target_link_libraries(rdp-native PRIVATE
    freerdp_client3
    freerdp3
    winpr3
    openh264
    ossl_ssl
    ossl_crypto
    ${android-lib}
    ${mediandk-lib}
    ${glesv2-lib}
    ${egl-lib}
    ${jnigraphics-lib}
    ${log-lib}
)
