cmake_minimum_required(VERSION 3.22)
project(dmc3_probe CXX)
set(GLSLC ${ANDROID_NDK}/shader-tools/linux-x86_64/glslc)
foreach(s vert frag)
  add_custom_command(OUTPUT ${s}.inc DEPENDS shader.${s}
    COMMAND ${GLSLC} -mfmt=num ${CMAKE_CURRENT_SOURCE_DIR}/shader.${s} -o ${s}.inc)
endforeach()
add_library(dmc3_probe SHARED probe.cpp vert.inc frag.inc)
target_include_directories(dmc3_probe PRIVATE ${CMAKE_CURRENT_BINARY_DIR})
target_compile_features(dmc3_probe PRIVATE cxx_std_17)
target_link_libraries(dmc3_probe log dl)

# M2a presenter. Copied into jniLibs after linking, so the workflow needs no new step.
add_library(dmc3_gfx SHARED gfx_m2a.cpp)
target_compile_features(dmc3_gfx PRIVATE cxx_std_17)
target_link_libraries(dmc3_gfx android log dl)
target_link_options(dmc3_gfx PRIVATE -Wl,-z,max-page-size=16384)
set(JNI_OUT ${CMAKE_CURRENT_SOURCE_DIR}/../../app/src/main/jniLibs/${ANDROID_ABI})
add_custom_command(TARGET dmc3_gfx POST_BUILD
  COMMAND ${CMAKE_COMMAND} -E make_directory ${JNI_OUT}
  COMMAND ${CMAKE_COMMAND} -E copy $<TARGET_FILE:dmc3_gfx> ${JNI_OUT}/)

# M2b DXVK D3D9 DXT1/DXT5 test presenter
if(DEFINED DXVK_NATIVE_INCLUDE AND EXISTS "${DXVK_NATIVE_INCLUDE}/directx/d3d9.h")
  add_library(dmc3_m2b SHARED gfx_m2b.cpp)
  target_compile_features(dmc3_m2b PRIVATE cxx_std_17)
  target_compile_definitions(dmc3_m2b PRIVATE DXVK_WSI_ANDROID=1 NOMINMAX)
  target_include_directories(dmc3_m2b PRIVATE
    "${DXVK_NATIVE_INCLUDE}"
    "${DXVK_NATIVE_INCLUDE}/directx"
    "${DXVK_NATIVE_INCLUDE}/windows")
  target_link_libraries(dmc3_m2b android log dl)
  target_link_options(dmc3_m2b PRIVATE -Wl,-z,max-page-size=16384)
  add_custom_command(TARGET dmc3_m2b POST_BUILD
    COMMAND ${CMAKE_COMMAND} -E make_directory ${JNI_OUT}
    COMMAND ${CMAKE_COMMAND} -E copy $<TARGET_FILE:dmc3_m2b> ${JNI_OUT}/)
endif()

add_library(dmc3_m4 SHARED gfx_m4.cpp)
target_link_libraries(dmc3_m4 android log dl)
