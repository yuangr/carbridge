"""Offline tests: malformed device input and exact USB request allowlist."""
from pathlib import Path
import runpy
import unittest
from unittest import mock
import contextlib
import io
import json
import sys
import types

m = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'scripts/read-box-usb-descriptors.py'))


def configuration(value=3):
    return bytes([9,2,25,0,1,value,0,128,50, 9,4,0,0,1,6,1,1,0, 7,5,129,2,0,2,0])


class FakeDevice:
    idVendor, idProduct, bNumConfigurations = 0x05AC, 0x12A8, 4

    def __init__(self, fail_index=None):
        self.calls=[]
        self.fail_index=fail_index

    def ctrl_transfer(self, kind, request, value, index, size, timeout):
        self.calls.append((kind,request,value,index,size,timeout))
        if (kind,index,timeout) != (0x80,0,1000):
            raise AssertionError('unsafe request')
        if request == 8:
            return b'\x03'
        if request != 6 or not 0x200 <= value <= 0x203:
            raise AssertionError('unexpected USB operation')
        if value & 255 == self.fail_index:
            raise OSError(13, 'PRIVATE_IDENTIFIER_DO_NOT_LOG')
        return configuration((value & 255)+1)[:size]


class DescriptorTests(unittest.TestCase):
    def run_main(self, package):
        device=FakeDevice()
        core=types.ModuleType('usb.core');core.find=mock.Mock(return_value=[device])
        util=types.ModuleType('usb.util');util.dispose_resources=mock.Mock()
        usb=types.ModuleType('usb');usb.core=core;usb.util=util
        stream=io.StringIO()
        modules={'usb':usb,'usb.core':core,'usb.util':util,'libusb_package':package}
        with mock.patch.dict(sys.modules,modules), mock.patch.object(sys,'argv',['probe','--confirm-box','--packaged-backend']), contextlib.redirect_stdout(stream):
            result=m['main']()
        return result,json.loads(stream.getvalue()),core,util,device

    def test_packaged_backend_missing_before_device_query(self):
        result,report,core,util,device=self.run_main(None)
        self.assertEqual((result,report['status']),(2,'MISSING_LIBUSB_PACKAGE'))
        core.find.assert_not_called();util.dispose_resources.assert_not_called()
        self.assertEqual(device.calls,[])

    def test_packaged_backend_unavailable_before_device_query(self):
        package=types.ModuleType('libusb_package');package.get_libusb1_backend=lambda:None
        result,report,core,util,device=self.run_main(package)
        self.assertEqual((result,report['status']),(2,'PACKAGED_BACKEND_UNAVAILABLE'))
        core.find.assert_not_called();self.assertEqual(device.calls,[])

    def test_explicit_backend_forwarded_and_resources_closed(self):
        backend=object()
        package=types.ModuleType('libusb_package');package.get_libusb1_backend=lambda:backend
        result,report,core,util,device=self.run_main(package)
        self.assertEqual((result,report['status']),(0,'COMPLETE'))
        core.find.assert_called_once_with(find_all=True,idVendor=0x05AC,idProduct=0x12A8,backend=backend)
        util.dispose_resources.assert_called_once_with(device)

    def test_four_configurations_without_switching(self):
        device=FakeDevice()
        report=m['inspect'](device)
        self.assertEqual(report['status'],'COMPLETE')
        self.assertTrue(report['active_unchanged'])
        self.assertEqual([c['descriptor']['value'] for c in report['configurations']],[1,2,3,4])
        self.assertEqual(len(device.calls),10)
        self.assertEqual(report['configurations'][2]['descriptor']['interfaces'][0]['device_class'],6)

    def test_failure_is_partial_and_redacted(self):
        report=m['inspect'](FakeDevice(fail_index=1))
        self.assertEqual(report['status'],'PARTIAL')
        self.assertEqual(report['configurations'][1]['errno'],13)
        self.assertNotIn('PRIVATE_IDENTIFIER',str(report))
        self.assertTrue(report['active_unchanged'])

    def test_write_and_interface_requests_rejected_before_io(self):
        device=FakeDevice()
        for request,value,size in [(9,3,1),(11,1,1),(6,0x300,255),(6,0x210,9),(6,0x200,4097)]:
            with self.assertRaises(ValueError):
                m['read_in'](device,request,value,size)
        self.assertEqual(device.calls,[])

    def test_bad_lengths_and_counts(self):
        good=configuration()
        samples=[good[:8],good[:-1],good+b'\x00',bytes([9,2,255,255])+good[4:]]
        for offset,value in [(0,8),(1,3),(4,2),(5,0),(9,0),(10,5),(13,2),(18,1)]:
            bad=bytearray(good);bad[offset]=value;samples.append(bytes(bad))
        for sample in samples:
            with self.assertRaises(ValueError):
                m['parse_configuration'](sample)

    def test_class_specific_bytes_not_emitted(self):
        data=bytearray(configuration());data.extend([4,255,171,205]);data[2]=len(data)
        result=m['parse_configuration'](bytes(data))
        self.assertEqual(result['other_descriptors'],[dict(type=255,length=4)])
        self.assertNotIn('171',str(result));self.assertNotIn('205',str(result))


if __name__ == '__main__':
    unittest.main()
