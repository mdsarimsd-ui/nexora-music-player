cmake_minimum_required(VERSION 3.22.1)
project(nexora_dsp_host_tests LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

enable_testing()

find_package(Threads REQUIRED)

set(NEXORA_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../main/cpp")

add_executable(
    nexora_dsp_host_tests
    DspUnitTests.cpp
    "${NEXORA_CPP_DIR}/DspProcessor.cpp"
    "${NEXORA_CPP_DIR}/ParametricEq.cpp"
    "${NEXORA_CPP_DIR}/dsd/DsdDecimator.cpp"
)

target_include_directories(
    nexora_dsp_host_tests
    PRIVATE
    "${NEXORA_CPP_DIR}"
)

target_compile_options(
    nexora_dsp_host_tests
    PRIVATE
    -O2
    -Wall
    -Wextra
    -Wpedantic
    -Wconversion
    -Wshadow
)

target_link_libraries(
    nexora_dsp_host_tests
    PRIVATE
    Threads::Threads
)

add_test(NAME nexora_dsp_host_tests COMMAND nexora_dsp_host_tests)
