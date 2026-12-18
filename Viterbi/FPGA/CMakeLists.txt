cmake_minimum_required(VERSION 3.16)
project(tb_Viterbi_fpga CXX)

set(STREAMPU_DIR "" CACHE PATH "Sources de StreamPU (par exemple <aff3ct>/lib/streampu)")
if(NOT EXISTS "${STREAMPU_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "Préciser -DSTREAMPU_DIR=<chemin des sources de StreamPU>")
endif()
if(NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE Release)
endif()

set(SPU_TESTS OFF CACHE BOOL "")
set(SPU_STACKTRACE OFF CACHE BOOL "")
add_subdirectory("${STREAMPU_DIR}" streampu)

set(ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../..")
add_executable(tb_Viterbi_fpga
    tb_Viterbi_fpga.cpp
    ${ROOT}/Common/streampu/Comparator.cpp
    ${ROOT}/Common/streampu/Packer.cpp
    ${ROOT}/Common/streampu/SerialPort.cpp
    ${ROOT}/Viterbi/CPP/Conv_encoder.cpp
    ${ROOT}/Viterbi/CPP/Viterbi_decoder.cpp)
target_include_directories(tb_Viterbi_fpga PRIVATE ${ROOT}/Common/streampu ${ROOT}/Viterbi/CPP)
find_package(Threads REQUIRED)
target_link_libraries(tb_Viterbi_fpga PRIVATE spu-static-lib Threads::Threads)
