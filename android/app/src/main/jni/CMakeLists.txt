# Builds only the "adb" pairing-crypto library (SPAKE2 handshake + AES-GCM cipher behind adb's
# Wireless Debugging pairing), adapted from Shizuku (https://github.com/RikkaApps/Shizuku),
# Apache License 2.0. Shizuku's own starter/root-shell native pieces are not needed here.
cmake_minimum_required(VERSION 3.22)

project("dexhere")

set(CMAKE_CXX_STANDARD 17)

add_compile_options(-fno-exceptions -fno-rtti)

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    add_compile_options(-Os)
endif ()

find_package(boringssl REQUIRED CONFIG)
find_package(cxx REQUIRED CONFIG)

add_library(adb SHARED adb_pairing.cpp)
target_link_libraries(adb log boringssl::crypto_static cxx::cxx)
