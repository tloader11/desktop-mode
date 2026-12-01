# SPDX-License-Identifier: Apache-2.0
logcat -d -v time 2>/dev/null | grep "virtualizationmanager::crosvm: Running crosvm with args" | tail -1 > /data/local/tmp/args.txt
wc -c < /data/local/tmp/args.txt
sed 's/", "/\n/g' /data/local/tmp/args.txt | grep -nE "gpu|display|virgl|gfxstream|wayland|context|vulkan|angle|egl|gles|input|snd|vhost" 
