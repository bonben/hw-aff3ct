cmake_minimum_required(VERSION 3.16)
project(polar_sc_bench CXX)

# AFF3CT compilé en bibliothèque statique (voir README) : -DAFF3CT_BUILD=<dossier de build d'AFF3CT>
set(AFF3CT_BUILD "${CMAKE_CURRENT_SOURCE_DIR}/build-aff3ct" CACHE PATH "Dossier de build d'AFF3CT")
file(GLOB AFF3CT_CMAKE_DIR "${AFF3CT_BUILD}/lib/cmake/aff3ct-*")
find_package(AFF3CT CONFIG REQUIRED HINTS ${AFF3CT_CMAKE_DIR})
find_package(Threads REQUIRED)

if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -march=native -funroll-loops")

add_executable(polar_sc_bench src/main.cpp)
target_link_libraries(polar_sc_bench PRIVATE aff3ct::aff3ct-static-lib Threads::Threads)

add_executable(polar_scl_bench src/main_scl.cpp)
target_link_libraries(polar_scl_bench PRIVATE aff3ct::aff3ct-static-lib Threads::Threads)

add_executable(polar_scl_folded_bench src/main_scl_folded.cpp)
target_link_libraries(polar_scl_folded_bench PRIVATE aff3ct::aff3ct-static-lib Threads::Threads)
