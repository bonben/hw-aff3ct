#!/usr/bin/env python3
"""Envoie une commande brute à la carte : run_ctl.py start | stop"""
import glob, sys, time, serial
s = serial.Serial(glob.glob("/dev/serial/by-id/*Digilent*if01*")[0], 1000000, timeout=1)
s.write(b"\x03" if sys.argv[1] == "start" else b"\x04"); s.flush(); time.sleep(0.05)
