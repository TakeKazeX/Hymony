cmake_minimum_required(VERSION 3.22.1)
project(hymony_action C)

add_executable(hymony_action air_action.c)
target_compile_options(hymony_action PRIVATE -Wall -Wextra -O2)
set_target_properties(hymony_action PROPERTIES
    OUTPUT_NAME "libhymony_action.so"
    PREFIX ""
    SUFFIX ""
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_LIBRARY_OUTPUT_DIRECTORY}"
)
