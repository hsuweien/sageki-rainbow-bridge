cmake_minimum_required(VERSION 3.22.1)

project(sageki_lunatic_fix LANGUAGES CXX)

find_package(shadowhook REQUIRED CONFIG)

add_library(
    sageki_lunatic_fix
    SHARED
    sageki_lunatic_fix.cpp
)

set_target_properties(sageki_lunatic_fix PROPERTIES
    CXX_STANDARD 17
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF
)

# Header-only compile dependency on shadowhook: we dlopen/dlsym libshadowhook.so
# explicitly at runtime so libsageki_lunatic_fix.so carries no DT_NEEDED entry
# that Android's isolated linker namespace could fail to resolve under NPatch.
target_include_directories(sageki_lunatic_fix PRIVATE
    $<TARGET_PROPERTY:shadowhook::shadowhook,INTERFACE_INCLUDE_DIRECTORIES>
)

target_compile_options(sageki_lunatic_fix PRIVATE
    -fvisibility=hidden
    -Wall
    -Wextra
)

target_link_options(sageki_lunatic_fix PRIVATE
    -Wl,-z,max-page-size=16384
)

target_link_libraries(sageki_lunatic_fix
    PRIVATE
    log
    dl
)
