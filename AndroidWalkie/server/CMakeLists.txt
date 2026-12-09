cmake_minimum_required(VERSION 3.16)
project(GhitaraPhoneServer LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

find_package(Threads REQUIRED)
find_package(nlohmann_json 3.2.0 REQUIRED)

add_executable(phone_server server.cpp)

target_link_libraries(phone_server
    PRIVATE
        nlohmann_json::nlohmann_json
        Threads::Threads
	-lssl -lcrypto
)

