cmake_minimum_required(VERSION 3.22.1)
project(fflab_native C)

add_library(cpu_affinity SHARED cpu_affinity.c)
target_link_libraries(cpu_affinity PRIVATE dl)
target_link_options(cpu_affinity PRIVATE "-Wl,-z,max-page-size=16384")
target_compile_options(cpu_affinity PRIVATE -O2 -Wall -Wextra)

add_library(turbo_yuv SHARED turbo_yuv_native.c)
target_link_libraries(turbo_yuv PRIVATE android dl m)
target_link_options(turbo_yuv PRIVATE "-Wl,-z,max-page-size=16384")
target_compile_options(turbo_yuv PRIVATE -O3 -Wall -Wextra)

