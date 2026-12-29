cmake_minimum_required(VERSION 3.22.1)
project(fieldlab LANGUAGES CXX)
add_library(fieldlab SHARED bridge.cpp)
target_compile_features(fieldlab PRIVATE cxx_std_20)
target_include_directories(fieldlab PRIVATE "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../core")
target_compile_options(fieldlab PRIVATE
    -Wall -Wextra -Werror -ffp-contract=off
    "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}/../../../../..=/fieldlab"
    "-ffile-prefix-map=${CMAKE_BINARY_DIR}=/build"
)
target_link_options(fieldlab PRIVATE -Wl,--build-id=none)
