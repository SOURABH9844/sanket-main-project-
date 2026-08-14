# CMakeLists.txt — native Snake Scanner image preprocessing engine
#
# Wire this up in app/build.gradle:
#
#   android {
#       externalNativeBuild {
#           cmake {
#               path "src/main/cpp/CMakeLists.txt"
#               version "3.22.1"
#           }
#       }
#   }

cmake_minimum_required(VERSION 3.22.1)
project("snake_classifier")

add_library(
        snake_classifier
        SHARED
        snake_classifier.cpp
)

find_library(log-lib log)

target_link_libraries(
        snake_classifier
        ${log-lib}
)

target_compile_options(snake_classifier PRIVATE -O3 -Wall -Wextra)
