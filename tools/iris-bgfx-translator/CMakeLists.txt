cmake_minimum_required(VERSION 3.16)
project(iris_bgfx_translator LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(glslang CONFIG REQUIRED)
find_package(spirv_cross_core CONFIG REQUIRED)
find_package(spirv_cross_glsl CONFIG REQUIRED)

add_library(iris_bgfx_translator IrisBgfxTranslator.cpp)
target_include_directories(iris_bgfx_translator PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
if(TARGET glslang::glslang)
  target_link_libraries(iris_bgfx_translator PUBLIC glslang::glslang)
else()
  target_link_libraries(iris_bgfx_translator PUBLIC glslang)
endif()
if(TARGET spirv-cross-glsl)
  target_link_libraries(iris_bgfx_translator PUBLIC spirv-cross-glsl spirv-cross-core)
else()
  target_link_libraries(iris_bgfx_translator PUBLIC spirv_cross_glsl spirv_cross_core)
endif()

add_executable(test_iris_translator test_iris_translator.cpp)
target_link_libraries(test_iris_translator PRIVATE iris_bgfx_translator)

enable_testing()
set(IRIS_SHADERC "" CACHE FILEPATH "Path to the bgfx shaderc executable")
set(IRIS_BGFX_SHADER_INCLUDE "" CACHE PATH "Directory containing bgfx_shader.sh")
if(IRIS_SHADERC AND IRIS_BGFX_SHADER_INCLUDE)
  add_test(NAME iris_shader_conversion
    COMMAND test_iris_translator --shaderc "${IRIS_SHADERC}"
            --include "${IRIS_BGFX_SHADER_INCLUDE}"
            --output-dir "${CMAKE_CURRENT_BINARY_DIR}/generated")
endif()
