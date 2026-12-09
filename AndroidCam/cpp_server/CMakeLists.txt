cmake_minimum_required(VERSION 3.16)
project(ghitara_cam_server CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(Threads REQUIRED)

add_executable(ghitara_cam_server server.cpp)
target_link_libraries(ghitara_cam_server PRIVATE Threads::Threads)
