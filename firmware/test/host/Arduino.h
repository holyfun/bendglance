#pragma once
#include <cstdint>
#include <cstddef>
#include <cstdio>
#include <cstring>
#define PROGMEM
#define HIGH 1
#define LOW 0
#define OUTPUT 1
inline void pinMode(int,int) {}
inline void digitalWrite(int,int) {}
class Print { public: virtual ~Print() = default; virtual size_t write(uint8_t)=0; };
