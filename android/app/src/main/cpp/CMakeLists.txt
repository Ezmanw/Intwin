cmake_minimum_required(VERSION 3.22)
project(intwin C)
add_library(intwin SHARED blit.c)
target_link_libraries(intwin android log)
