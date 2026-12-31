cmake_minimum_required(VERSION 3.22)
project(studio_align CXX)
set(CMAKE_CXX_STANDARD 17)
add_library(studio_align SHARED align.cpp room.cpp jni.cpp)
# Fast in debug builds too; Android 15 needs 16 KB pages.
target_compile_options(studio_align PRIVATE -O3 -Wall -Wextra -fvisibility=hidden)
target_link_options(studio_align PRIVATE -Wl,-z,max-page-size=16384)
