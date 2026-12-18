import unittest

try:
    import numpy as np

    from training import compare_app_models as compare
except ImportError:
    compare = None


@unittest.skipIf(compare is None, "numpy and opencv are not installed")
class CompareTest(unittest.TestCase):
    def test_boxes_return_to_photo_pixels_in_either_layout(self):
        canvas, scale, left, top = compare.letterbox(np.zeros((360, 640, 3), np.uint8))
        self.assertEqual((canvas.shape, scale, left, top), ((320, 320, 3), 0.5, 0, 70))
        output = np.zeros((1, 4 + len(compare.CLASSES), 3), np.float32)
        output[0, :4, 0] = 0.5, 0.5, 0.25, 0.125  # the centre, 80 x 40 model pixels
        output[0, :4, 1] = 0.5, 0.5, 0.25, 0.130  # the same object again
        output[0, 4 + 2, :2] = 0.9, 0.8
        for raw in (output, output.transpose(0, 2, 1)):
            (c, score, box), = compare.detections(raw, scale, left, top)
            self.assertEqual((compare.CLASSES[c], round(score, 2)), ("car", 0.9))
            np.testing.assert_allclose(box, (240, 140, 160, 80), atol=1e-3)


if __name__ == "__main__":
    unittest.main()
