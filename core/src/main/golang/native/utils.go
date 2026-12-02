package main

//#include <stdlib.h>
import "C"

import (
	"encoding/json"
	"reflect"
	"unsafe"
)

func marshalJson(obj any) *C.char {
	res, err := json.Marshal(obj)
	if err != nil {
		panic(err.Error())
	}

	n := len(res)
	ptr := C.malloc(C.size_t(n + 1))
	if ptr == nil {
		panic("C.malloc failed")
	}
	buf := unsafe.Slice((*byte)(ptr), n+1)
	copy(buf, res)
	buf[n] = 0
	return (*C.char)(ptr)
}

func marshalString(obj any) *C.char {
	if obj == nil {
		return nil
	}

	switch o := obj.(type) {
	case error:
		return C.CString(o.Error())
	case string:
		return C.CString(o)
	}

	panic("invalid marshal type " + reflect.TypeOf(obj).Name())
}
