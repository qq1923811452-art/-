cmake_minimum_required(VERSION 3.22.1)
project(mistbell_vector_neon LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(VECTOR_SOURCES vector_neon_search.cpp)
set(MISTBELL_ENABLE_SDOT OFF)

if(ANDROID_ABI STREQUAL "arm64-v8a" OR CMAKE_SYSTEM_PROCESSOR MATCHES "^(aarch64|arm64)$")
    list(APPEND VECTOR_SOURCES vector_neon_sdot.cpp)
    set(MISTBELL_ENABLE_SDOT ON)
    # Compile ONLY the dotprod kernel unit with +dotprod so baseline arm64-v8a devices never hit SIGILL.
    set_source_files_properties(
        vector_neon_sdot.cpp
        PROPERTIES COMPILE_OPTIONS "-march=armv8.2-a+dotprod"
    )
endif()

add_library(mistbell_vector_neon SHARED ${VECTOR_SOURCES})

if(MISTBELL_ENABLE_SDOT)
    target_compile_definitions(mistbell_vector_neon PRIVATE MISTBELL_HAS_SDOT_UNIT=1)
endif()

target_compile_options(
    mistbell_vector_neon
    PRIVATE
    -O3
    -fvisibility=hidden
    -fno-exceptions
    -fno-rtti
)
