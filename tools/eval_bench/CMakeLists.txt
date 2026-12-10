cmake_minimum_required(VERSION 3.22)
project(eval_bench LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(TRANSCRIBE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../third_party/transcribe.cpp")
set(TRANSCRIBE_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_CLI OFF CACHE BOOL "" FORCE)
set(TRANSCRIBE_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)

add_subdirectory("${TRANSCRIBE_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/transcribe_build" EXCLUDE_FROM_ALL)
target_include_directories(transcribe PUBLIC "${TRANSCRIBE_ROOT}/include")

add_executable(eval_bench main.cpp)
target_link_libraries(eval_bench PRIVATE transcribe)
