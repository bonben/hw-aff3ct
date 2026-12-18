#!/bin/bash
# Température et tension du coeur lues par le capteur interne du FPGA (JTAG) : valeur courante, min et max depuis la configuration
openFPGALoader -b nexys_a7_100 -X 2>&1 | tr -d '\n' | sed -E 's/.*"temp": ([0-9.]+).*"maxtemp": ([0-9.]+).*"vccint": ([0-9.]+).*"maxvccint": ([0-9.]+).*"minvccint": ([0-9.]+).*/T=\1 C (max \2)  Vccint=\3 V (max \4, min \5)\n/'
