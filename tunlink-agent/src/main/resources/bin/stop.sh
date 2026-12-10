#!/bin/bash
# tunlink client 停止脚本
cd `dirname $0`
BIN_DIR=`pwd`
cd ..
DEPLOY_DIR=`pwd`
LOGS_DIR=$DEPLOY_DIR/logs
if [ ! -d $LOGS_DIR ]; then
    mkdir $LOGS_DIR
fi
STDOUT_FILE=$LOGS_DIR/stdout.log

PID_FILE=$BIN_DIR/app.pid
PID=""
if [ -f $PID_FILE ]; then
    PID=`cat $PID_FILE`
    if [ -n "$PID" ] && ! ps -f -p $PID > /dev/null 2>&1; then
        PID=""
    fi
fi

# 兼容：pid 文件不存在时回退到 ps 查找
if [ -z "$PID" ]; then
    PID=`ps -ef | grep -v grep | grep "$DEPLOY_DIR/conf" | awk '{print $2}'`
fi

echo "PID: $PID"
if [ -z "$PID" ]; then
    echo "ERROR: The tunlink client does not started!"
    rm -f $PID_FILE
    exit 1
fi

echo -e "Stopping the tunlink client ...\c"
kill $PID > $STDOUT_FILE 2>&1

COUNT=0
while [ $COUNT -lt 1 ]; do
    echo -e ".\c"
    sleep 1
    COUNT=1
    PID_EXIST=`ps -f -p $PID | grep java`
    if [ -n "$PID_EXIST" ]; then
        COUNT=0
    fi
done

rm -f $PID_FILE
echo "stopped"
echo "PID: $PID"
