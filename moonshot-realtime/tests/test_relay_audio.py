import tempfile, unittest
from pathlib import Path
from relay_audio import HEADER,decode,score

def words(text):
    return [dict(word=w,startMs=i*100,endMs=i*100+95) for i,w in enumerate(text.split())]

class RelayAudioTest(unittest.TestCase):
    def test_filler(self):
        self.assertEqual(score(0,words("Let me check five"))["meaningfulMs"],300)
        self.assertEqual(score(0,words("Let me check"))["status"],"review")
    def test_cricket(self):
        self.assertEqual(score(1,words("draw 379 480 307 for"))["status"],"review")
        self.assertEqual(score(1,words("draw 379 480 307 for six"))["sufficientMs"],595)
        self.assertEqual(score(1,words("draw 379 480 307 for sixteen"))["status"],"review")
    def test_timing(self):
        with tempfile.TemporaryDirectory() as d:
            f=Path(d)/"x.pcmtrace"
            buf=b"".join(HEADER.pack(ns,i*480,48000,1,960)+bytes(960)
                         for i,ns in enumerate([10000000,35000000]))
            f.write_bytes(buf)
            row=dict(invalid=False,samples=960,endpointNs=10000000)
            _,_,stamp,_=decode(f,row)
            self.assertEqual(stamp(240),5)
            self.assertEqual(stamp(480),25)
            f.write_bytes(buf[:-1])
            with self.assertRaises(ValueError):decode(f,row)

if __name__=="__main__":unittest.main()
