import contextlib
import io
import unittest
from concurrent.futures import ThreadPoolExecutor

from training import prepare_v2_data as prepare
from training import train_v2
from training.prepare_v2_data import Box, clean, merge, own_bonnet

NOTHING = frozenset()
VEHICLES = frozenset(prepare.UVH_CLASSES.values())


def classes(boxes):
    return sorted(b.cls for b in boxes)


class MergeTest(unittest.TestCase):
    def test_auto_rickshaw_replaces_the_coco_models_truck(self):
        auto, truck = Box("autorickshaw", (100, 100, 200, 200), 0.6), Box("truck", (102, 98, 203, 201), 0.9)
        self.assertEqual(merge([], NOTHING, [auto], [truck]), [auto])

    def test_people_on_bikes_become_riders_and_the_bike_box_is_tight(self):
        whole = Box("motorcycle", (100, 100, 160, 260), 0.9, with_rider=True)
        tight, on_bike = Box("motorcycle", (100, 170, 160, 260), 0.8), Box("person", (105, 100, 155, 220), 0.8)
        walking = Box("person", (300, 100, 340, 220), 0.8)
        for human, labelled, vehicles in (([], NOTHING, [whole]), ([whole], VEHICLES, [])):
            with self.subTest(labelled=bool(labelled)):
                merged = merge(human, labelled, vehicles, [tight, on_bike, walking])
                self.assertEqual(classes(merged), ["motorcycle", "person", "rider"])
                self.assertIn(tight.xyxy, [b.xyxy for b in merged if b.cls == "motorcycle"])

    def test_rider_is_cut_off_a_bike_that_has_no_tight_box(self):
        whole, rider = Box("motorcycle", (100, 100, 160, 200), 1, True), Box("person", (105, 100, 155, 170), 0.8)
        bike, = (b for b in merge([whole], VEHICLES, [], [rider]) if b.cls == "motorcycle")
        self.assertEqual(bike.xyxy, (100, 135, 160, 200))
        bike, = merge([whole], VEHICLES, [], [])
        self.assertEqual(bike.xyxy, whole.xyxy)

    def test_someone_beside_a_bike_is_not_a_rider(self):
        bike, person = Box("bicycle", (100, 170, 200, 260)), Box("person", (190, 100, 240, 260))
        self.assertEqual(classes(merge([bike, person], VEHICLES | {"person"}, [], [])), ["bicycle", "person"])

    def test_people_in_vehicles_are_dropped_but_people_in_front_are_kept(self):
        car, driver = Box("car", (100, 100, 300, 200)), Box("person", (150, 110, 180, 150), 0.8)
        crossing = Box("person", (200, 110, 240, 205), 0.8)
        self.assertEqual(merge([car], VEHICLES, [], [driver, crossing]), [car, crossing])
        auto, seated = Box("autorickshaw", (100, 100, 300, 300)), Box("person", (150, 130, 200, 295), 0.8)
        self.assertEqual(merge([auto], VEHICLES, [], [seated]), [auto])

    def test_models_never_add_a_class_the_source_labelled(self):
        found = [Box(c, (10 * i, 0, 10 * i + 9, 50), 0.9) for i, c in enumerate(prepare.CLASSES)]
        self.assertEqual(merge([], frozenset(prepare.CLASSES), found, found), [])

    def test_bonnet_and_specks_are_dropped(self):
        self.assertTrue(own_bonnet(Box("car", (380, 810, 1920, 985)), 1920, 994))
        self.assertFalse(own_bonnet(Box("truck", (600, 10, 1800, 990)), 1920, 994))
        boxes = [Box("car", (-5, 10, 100, 80)), Box("car", (50, 50, 58, 90))]
        self.assertEqual([b.xyxy for b in clean(boxes, 1920, 1080)], [(0, 10, 100, 80)])


class SourceTest(unittest.TestCase):
    def test_classes_are_the_apps_and_names_pass_the_idd_check(self):
        for mapping in (prepare.UVH_CLASSES, prepare.COCO_CLASSES, prepare.OPEN_IMAGES_CLASSES):
            self.assertLessEqual(set(mapping.values()), set(prepare.CLASSES))
        for url in (prepare.DASHCAM, prepare.UVH, prepare.VEHICLE_MODEL[0], prepare.GENERAL_MODEL[0]):
            self.assertFalse([m for m in train_v2.IDD_MARKERS if m in url.lower()])

    def test_failed_downloads_are_skipped_and_order_is_kept(self):
        def job(n):
            if n % 4 == 0:
                raise OSError("gone")
            return n

        with ThreadPoolExecutor(3) as pool, contextlib.redirect_stdout(io.StringIO()) as out:
            self.assertEqual(list(prepare.in_order(pool, job, range(10), ahead=4)), [1, 2, 3, 5, 6, 7, 9])
        self.assertIn("3 downloads failed", out.getvalue())


if __name__ == "__main__":
    unittest.main()
