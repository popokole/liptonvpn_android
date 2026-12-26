cmake_minimum_required(VERSION 3.22.1)
project("lipton_native")

add_library(lipton_native SHARED src/main/cpp/native_spawn.c)

# NDK r25 does not align ELF load segments for 16 KiB pages by default.
target_link_options(lipton_native PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384")

find_library(log-lib log)
target_link_libraries(lipton_native ${log-lib})
