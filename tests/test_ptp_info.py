from pathlib import Path
import runpy
import struct
import unittest
from unittest import mock
import contextlib
import io
import sys

m = runpy.run_path(str(Path(__file__).resolve().parents[1] / 'scripts/read-box-ptp-info.py'))


def text(value):
    encoded=(value+'\x00').encode('utf-16-le')
    return bytes([len(encoded)//2])+encoded


def dataset():
    data=struct.pack('<HIH',100,6,100)+text('PRIVATE_EXTENSION')+struct.pack('<H',0)
    for values in ([0x1001,0x1004],[0x4002],[0x5001],[],[0x3801]):
        data+=struct.pack('<I',len(values))+b''.join(struct.pack('<H',v) for v in values)
    return data+b''.join(text(v) for v in ['PRIVATE_MANUFACTURER','PRIVATE_MODEL','PRIVATE_VERSION','PRIVATE_SERIAL'])


def frame(kind,code,payload=b'',txn=0):
    return struct.pack('<IHHI',12+len(payload),kind,code,txn)+payload


def descriptor():
    return bytes([9,2,39,0,1,3,0,192,50,9,4,0,0,3,6,1,1,0,
                  7,5,2,2,0,2,0,7,5,129,2,0,2,0,7,5,131,3,64,0,10])


class Device:
    idVendor,idProduct=0x05AC,0x12A8

    def __init__(self,chunks=None,config=3,alt=0,short_write=False):
        self.chunks=list(chunks if chunks is not None else [frame(2,0x1001,dataset())+frame(3,0x2001)])
        self.config=config;self.alt=alt;self.short_write=short_write
        self.calls=[]

    def ctrl_transfer(self,kind,request,value,index,size,timeout):
        self.calls.append(('control',kind,request,value,index,size))
        if (kind,request,value,index,size)==(0x80,8,0,0,1):
            return bytes([self.config])
        if (kind,request,value,index) == (0x80,6,0x202,0):
            return descriptor()[:size]
        if (kind,request,value,index,size)==(0x81,10,0,0,1):
            return bytes([self.alt])
        raise AssertionError('unexpected control request')

    def write(self,endpoint,data,timeout):
        self.calls.append(('write',endpoint,bytes(data)))
        if endpoint!=2 or data!=m['COMMAND']:
            raise AssertionError('unsafe bulk command')
        return 11 if self.short_write else 12

    def read(self,endpoint,size,timeout):
        self.calls.append(('read',endpoint,size))
        if endpoint!=129 or size!=4096 or not 1<=timeout<=1000:
            raise AssertionError('unexpected read')
        if not self.chunks:
            raise OSError(110,'PRIVATE_TIMEOUT')
        return self.chunks.pop(0)


class Util:
    def __init__(self,claim_error=False,release_error=False,close_error=False):
        self.claim_error=claim_error;self.release_error=release_error;self.close_error=close_error
        self.calls=[]

    def claim_interface(self,device,number):
        self.calls.append(('claim',number))
        if number!=0:raise AssertionError('wrong interface')
        if self.claim_error:raise OSError(16,'PRIVATE_BUSY')

    def release_interface(self,device,number):
        self.calls.append(('release',number))
        if self.release_error:raise OSError(16,'PRIVATE_RELEASE')

    def dispose_resources(self,device):
        self.calls.append(('close',))
        if self.close_error:raise OSError(16,'PRIVATE_CLOSE')


class PtpTests(unittest.TestCase):
    def test_cli_requires_separate_claim_opt_in(self):
        with mock.patch.object(sys,'argv',['probe','--confirm-box']), contextlib.redirect_stderr(io.StringIO()):
            with self.assertRaises(SystemExit) as error:m['main']()
        self.assertEqual(error.exception.code,2)

    def test_keyboard_interrupt_releases_and_closes(self):
        device,util=Device(),Util()
        def interrupted(*args,**kwargs):raise KeyboardInterrupt()
        device.read=interrupted
        report=m['query'](device,util)
        self.assertEqual(report['status'],'CANCELED')
        self.assertTrue(report['interface_released']);self.assertTrue(report['resources_closed'])

    def test_success_and_exact_command(self):
        device,util=Device(),Util()
        report=m['query'](device,util)
        self.assertTrue(report['complete']);self.assertTrue(report['active_unchanged'])
        self.assertEqual(report['query_stage'], 'QUERY_COMPLETE')
        self.assertTrue(report['command_write_attempted']);self.assertTrue(report['alternate_confirmed'])
        self.assertEqual(report['capabilities']['operations'],[0x1001,0x1004])
        self.assertNotIn('PRIVATE',str(report))
        self.assertEqual(util.calls,[('claim',0),('release',0),('close',)])
        self.assertEqual([c for c in device.calls if c[0]=='write'],[('write',2,m['COMMAND'])])

    def test_same_io_error_has_distinct_control_and_write_stages(self):
        for fail_at in ('GET_INTERFACE', 'COMMAND_WRITE'):
            device, util = Device(), Util()
            original_control = device.ctrl_transfer
            original_write = device.write
            def control(kind, request, *args, **kwargs):
                if fail_at == 'GET_INTERFACE' and (kind, request) == (0x81, 10):
                    raise OSError(5, 'PRIVATE_CONTROL_DETAILS')
                return original_control(kind, request, *args, **kwargs)
            def write(*args, **kwargs):
                if fail_at == 'COMMAND_WRITE':
                    raise OSError(5, 'PRIVATE_WRITE_DETAILS')
                return original_write(*args, **kwargs)
            device.ctrl_transfer, device.write = control, write
            report = m['query'](device, util)
            self.assertEqual(report['error_stage'], fail_at)
            self.assertEqual(report['query_error']['errno'], 5)
            self.assertEqual(report['command_write_attempted'], fail_at == 'COMMAND_WRITE')
            self.assertEqual(report['alternate_confirmed'], fail_at == 'COMMAND_WRITE')
            self.assertFalse(report['request_sent'])
            self.assertNotIn('PRIVATE', str(report))
            self.assertTrue(report['interface_released'])
            self.assertTrue(report['resources_closed'])
            self.assertTrue(report['active_unchanged'])

    def test_receive_stage_and_claim_stage_do_not_mix_with_cleanup(self):
        for device, util, expected in [(Device([]), Util(), 'RECEIVE_CONTAINER'),
                                        (Device(), Util(claim_error=True), 'CLAIM_INTERFACE')]:
            report = m['query'](device, util)
            self.assertEqual(report['error_stage'], expected)
            self.assertTrue(report['resources_closed'])
            self.assertEqual(report['command_write_attempted'], expected == 'RECEIVE_CONTAINER')

    def test_byte_fragmentation(self):
        data=frame(2,0x1001,dataset())+frame(3,0x2001)
        # Stream itself must support arbitrary fragmentation without USB read-limit artefacts.
        stream=m['Stream']();frames=[]
        for b in data:
            stream.feed(bytes([b]))
            value=stream.pop()
            if value:frames.append(value)
        self.assertEqual(len(frames),2);self.assertEqual(stream.buffer,bytearray())
        self.assertEqual(m['device_info'](frames[0][2])['operations'],[0x1001,0x1004])

    def test_query_fragmentation(self):
        data=frame(2,0x1001,dataset())+frame(3,0x2001)
        self.assertTrue(m['query'](Device([data[i:i+13] for i in range(0,len(data),13)]),Util())['complete'])

    def test_busy_no_command_or_release(self):
        device,util=Device(),Util(claim_error=True)
        report=m['query'](device,util)
        self.assertFalse(report['claim_succeeded']);self.assertFalse(report['request_sent'])
        self.assertEqual(util.calls,[('claim',0),('close',)])
        self.assertNotIn('PRIVATE',str(report))

    def test_configuration_and_alt_guards(self):
        for device,status in [(Device(config=4),'CURRENT_CONFIGURATION_NOT_3'),(Device(alt=1),'ALTERNATE_SETTING_NOT_0')]:
            util=Util();report=m['query'](device,util)
            self.assertEqual(report['status'],status);self.assertFalse(report['request_sent'])
            self.assertFalse(any(c[0]=='write' for c in device.calls))

    def test_short_write_no_retry(self):
        device,util=Device(short_write=True),Util()
        report=m['query'](device,util)
        self.assertEqual(report['status'],'SHORT_COMMAND_WRITE')
        self.assertEqual(sum(c[0]=='write' for c in device.calls),1)
        self.assertIn(('release',0),util.calls)

    def test_reject_wrong_transaction_opcode_type_lengths(self):
        cases=[frame(2,0x1001,txn=1),frame(2,0x1002),frame(1,0x1001),
               struct.pack('<IHHI',11,2,0x1001,0),struct.pack('<IHHI',65537,2,0x1001,0),
               frame(3,0x1001),frame(3,0x2001,b'\x00')]
        for data in cases:
            report=m['query'](Device([data]),Util())
            self.assertFalse(report['complete']);self.assertTrue(report['interface_released'])

    def test_response_errors_and_missing_data(self):
        for data,status in [(frame(3,0x2005),'PTP_RESPONSE_NOT_OK'),(frame(3,0x2001),'OK_WITHOUT_DATA')]:
            report=m['query'](Device([data]),Util())
            self.assertEqual(report['status'],status);self.assertNotIn('capabilities',report)

    def test_duplicate_and_trailing_frames(self):
        data=frame(2,0x1001,dataset())
        for suffix,status in [(data,'DUPLICATE_DATA'),(frame(3,0x2001)+b'X','TRAILING_CONTAINER_BYTES')]:
            report=m['query'](Device([data+suffix]),Util())
            self.assertEqual(report['status'],status)

    def test_dataset_bounds_string_terminator_and_privacy(self):
        good=dataset()
        self.assertNotIn('PRIVATE',str(m['device_info'](good)))
        samples=[good[:-1],good+b'X',struct.pack('<HIH',100,6,100)+b'\x01AB',
                 struct.pack('<HIH',100,6,100)+b'\x00'+struct.pack('<HI',0,513)]
        for data in samples:
            with self.assertRaises(m['Failure']):m['device_info'](data)

    def test_timeout_cancellation_read_limits_and_cleanup(self):
        self.assertEqual(m['query'](Device([]),Util())['status'],'IO_OR_DESCRIPTOR_ERROR')
        self.assertEqual(m['query'](Device(),Util(),canceled=lambda:True)['status'],'CANCELED')
        counter=[0]
        def canceled():
            counter[0]+=1
            return counter[0]>=7
        util=Util();report=m['query'](Device([b'']*64),util,canceled=canceled)
        self.assertEqual(report['status'],'CANCELED');self.assertIn(('release',0),util.calls)
        self.assertEqual(m['query'](Device([b'']*64),Util())['status'],'READ_LIMIT')
        moments=iter([0,7])
        self.assertEqual(m['query'](Device(),Util(),clock=lambda:next(moments))['status'],'TIME_BUDGET')

    def test_release_and_close_failures_not_success(self):
        for util in (Util(release_error=True),Util(close_error=True)):
            report=m['query'](Device(),util)
            self.assertEqual(report['status'],'DEVICE_INFO_RECEIVED')
            self.assertFalse(report['complete']);self.assertNotIn('PRIVATE',str(report))

    def test_input_budget(self):
        stream=m['Stream']()
        with self.assertRaises(m['Failure']):stream.feed(b'\x00'*69633)


if __name__=='__main__':
    unittest.main()
