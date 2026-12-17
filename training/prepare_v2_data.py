"""Build the v2 training set from openly licensed road photos. Contains nothing from IDD.

    python training/prepare_v2_data.py --out /content/road_data

It writes the COCO layout that train_v2_colab.ipynb expects:
    train/ and valid/    images (longest side 640) + _annotations.coco.json
    sources.json         what was used, under which licence, and who made the labels
    ATTRIBUTION.csv      credit for every image; keep it with the model (CC BY needs it)

Sources, all usable commercially with credit:
    dashcam     Indian Road Driving Dataset, ThirdEye Labs (CC BY 4.0). Delhi NCR dashcam frames.
                Only the IMAGES are used. Its labels came from a detector of unknown origin whose
                class names match IDD's, so they are never read.
    uvh         UVH-26, AIM @ IISc (CC BY 4.0). Bengaluru traffic cameras, vehicles labelled by people.
    coco        COCO 2017 (labels CC BY 4.0), only photos whose own licence allows commercial use.
    openimages  Open Images (labels CC BY 4.0, photos CC BY 2.0), for signs, lights and cattle.

Objects that a source does not label are filled in by two models, neither trained on IDD:
    IISc RT-DETRv2-X trained on UVH-26 (Apache-2.0)   vehicles in the dashcam frames, with auto-rickshaws
    LibreYOLO9c trained on COCO (MIT)                 people, animals, traffic lights, bikes, cars
Without this step the detector would learn that, say, the people in UVH-26 are background.

Known gaps: traffic signs are labelled only in COCO (stop signs) and Open Images, and
vehicle_fallback only in UVH-26, so expect the model to be weak on both.
"""
import argparse
import csv
import hashlib
import io
import json
import random
import tarfile
import time
import urllib.error
import urllib.request
import zipfile
from collections import Counter, defaultdict, deque
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from typing import NamedTuple

CLASSES = (Path(__file__).resolve().parents[1]
           / "android_app/app/src/main/assets/idd_labels.txt").read_text().split()
FOUR_WHEEL = {"car", "truck", "bus", "autorickshaw", "vehicle_fallback"}
BIKES = {"motorcycle", "bicycle"}
MAX_SIDE, INPUT = 640, 320  # saved size; size the phone model sees

# Pinned, so a later change to a source cannot silently change the training set.
HF = "https://huggingface.co"
# A public copy of thirdeyelabs/indian-road-dataset; every image shard has the same SHA-256.
DASHCAM = f"{HF}/datasets/addu1209/indian-road-dataset/resolve/dc4c9e0428cdd441b61ee79fdf3274da160805bf"
DASHCAM_SHARDS = 646
UVH_REVISION = "59f82c57821e8a54dc40bc1f42e83909dbad0b70"
UVH = f"{HF}/datasets/iisc-aim/UVH-26/resolve/{UVH_REVISION}"
COCO = "http://images.cocodataset.org"
OPEN_IMAGES = "https://storage.googleapis.com/openimages"
OPEN_IMAGES_PHOTOS = "https://open-images-dataset.s3.amazonaws.com"
VEHICLE_MODEL = (f"{HF}/iisc-aim/UVH-26/resolve/4a22412775adb6f97f22735647afee976b4638a0/"
                 "weights/RT-DETRv2-X/UVH-26-MV-RT-DETRv2-X.pth",
                 "c61d628b65b7d5a4488ba471e780fb90d0c6b737fefeee459c4092463b7a165b")
GENERAL_MODEL = (f"{HF}/LibreYOLO/LibreYOLO9c/resolve/3f2ef063233ff203f9821a754d51dc4772315b8e/LibreYOLO9c.pt",
                 "567197cb51e967a09aab8efc9955f937bec693135896c321d373c93c751a4552")

# In the order IISc's model numbers them, starting from 1.
UVH_CLASSES = {"Hatchback": "car", "Sedan": "car", "SUV": "car", "MUV": "car", "Bus": "bus", "Truck": "truck",
               "Three-wheeler": "autorickshaw", "Two-wheeler": "motorcycle", "LCV": "truck", "Mini-bus": "bus",
               "Tempo-traveller": "bus", "Bicycle": "bicycle", "Van": "car", "Others": "vehicle_fallback"}
COCO_CLASSES = {"person": "person", "bicycle": "bicycle", "car": "car", "motorcycle": "motorcycle", "bus": "bus",
                "truck": "truck", "traffic light": "traffic_light", "stop sign": "traffic_sign",
                **dict.fromkeys(("cat", "dog", "horse", "sheep", "cow", "elephant"), "animal")}
COCO_LICENCES = {4, 5, 7, 8}  # attribution, share-alike, no known restrictions, US government
OPEN_IMAGES_CLASSES = {
    "/m/01mqdt": "traffic_sign", "/m/02pv19": "traffic_sign", "/m/015qff": "traffic_light",
    **dict.fromkeys(("/m/01xq0k1", "/m/0cnyhnx", "/m/03fwl", "/m/01x_v", "/m/07bgp", "/m/03k3r", "/m/0bt9lr",
                     "/m/0bwd_0j"), "animal"),
    **dict.fromkeys(("/m/0k4j", "/m/0pg52", "/m/0h2r6", "/m/012n7d"), "car"),
    "/m/01bjv": "bus", "/m/07r04": "truck", "/m/04_sv": "motorcycle", "/m/0199g": "bicycle",
    **dict.fromkeys(("/m/01g317", "/m/04yx4", "/m/03bt1vf", "/m/01bl7v", "/m/05r655"), "person")}
OPEN_IMAGES_ROAD = {"/m/01mqdt", "/m/02pv19", "/m/015qff"}                 # signs and lights
OPEN_IMAGES_CATTLE = {"/m/01xq0k1", "/m/0cnyhnx", "/m/03fwl", "/m/01x_v"}  # cattle, bull, goat, camel


class Box(NamedTuple):
    cls: str
    xyxy: tuple
    score: float = 1.0
    with_rider: bool = False  # UVH-26 draws one box around a two-wheeler and the people on it


class Photo(NamedTuple):
    source: str
    split: str
    name: str
    data: bytes
    boxes: list
    labelled: frozenset  # classes the source labelled itself, which the models must not add to
    credit: tuple        # author, licence, link


# ---------------------------------------------------------------- merging labels

def area(b):
    return max(0.0, b[2] - b[0]) * max(0.0, b[3] - b[1])


def inter(a, b):
    return area((max(a[0], b[0]), max(a[1], b[1]), min(a[2], b[2]), min(a[3], b[3])))


def iou(a, b):
    i = inter(a, b)
    return i / (area(a) + area(b) - i) if i else 0.0


def inside(a, b):
    """How much of a lies in b, from 0 to 1."""
    return inter(a, b) / area(a) if area(a) else 0.0


def same(a, b):
    return iou(a, b) > 0.55 or max(inside(a, b), inside(b, a)) > 0.9


def rides(person, bike):
    """A rider overlaps the bike, starts above it, and is neither beside it nor standing in front."""
    height, slack = bike[3] - bike[1], 0.15 * (bike[2] - bike[0])
    centre = (person[0] + person[2]) / 2
    return (inside(person, bike) > 0.2 and bike[0] - slack <= centre <= bike[2] + slack
            and person[1] < bike[1] + 0.2 * height
            and bike[1] + 0.2 * height < person[3] < bike[3] + 0.05 * height)


def occupant(person, vehicle):
    """Someone sitting in a vehicle: in its box and above the road. An auto-rickshaw's sides are open to the floor."""
    x1, y1, x2, y2 = vehicle.xyxy
    raised = 0 if vehicle.cls == "autorickshaw" else 0.15 * (y2 - y1)
    return inside(person, vehicle.xyxy) > 0.85 and person[3] < y2 - raised


def best_first(boxes):
    return sorted(boxes, key=lambda b: -b.score)


def merge(human, labelled, vehicles, general):
    """Combine a photo's own labels with the two models' boxes into one clean list."""
    # Four-wheelers. Auto-rickshaws go first: the COCO model has no such class and says car or truck.
    four = [b for b in human if b.cls in FOUR_WHEEL]
    autos = best_first(b for b in vehicles if b.cls == "autorickshaw")
    if "car" not in labelled:
        rest = best_first(b for b in (*vehicles, *general) if b.cls in FOUR_WHEEL and b.cls != "autorickshaw")
        for b in (*autos, *rest):
            if not any(same(b.xyxy, k.xyxy) for k in four):
                four.append(b)

    # Two-wheelers. The app's motorcycle box is the bike alone, so a tight box beats a bike-plus-rider one.
    models_add_bikes = not BIKES & labelled
    tight = [b for b in human if b.cls in BIKES and not b.with_rider]
    whole = [b for b in human if b.with_rider]
    if models_add_bikes:
        for b in best_first(b for b in vehicles if b.with_rider):
            if not any(same(b.xyxy, k.xyxy) for k in whole):
                whole.append(b)
    spare = best_first(b for b in general if b.cls in BIKES)
    bikes, loose = list(tight), []  # loose: bike-plus-rider boxes with no tight match
    for w in whole:
        match = next((b for b in spare if inside(b.xyxy, w.xyxy) > 0.75 and area(b.xyxy) > 0.25 * area(w.xyxy)), None)
        if match:
            spare.remove(match)
            bikes.append(Box(w.cls, match.xyxy, w.score))
        elif not any(same(w.xyxy, b.xyxy) for b in tight):
            loose.append(w)
    if models_add_bikes:
        for b in spare:
            if not any(same(b.xyxy, k.xyxy) for k in (*bikes, *loose)):
                bikes.append(b)

    people = [b for b in human if b.cls == "person"]
    if "person" not in labelled:
        for b in best_first(b for b in general if b.cls == "person"):
            if not any(iou(b.xyxy, k.xyxy) > 0.6 for k in people):
                people.append(b)
    out, ridden = list(four), set()
    for p in people:
        mount = next((i for i, w in enumerate(loose) if inside(p.xyxy, w.xyxy) > 0.6), None)
        if mount is not None:
            ridden.add(mount)
        if (mount is not None or any(inside(p.xyxy, w.xyxy) > 0.6 for w in whole)
                or any(rides(p.xyxy, b.xyxy) for b in bikes)):
            out.append(Box("rider", p.xyxy, p.score))
        elif not any(occupant(p.xyxy, v) for v in four):
            out.append(p)
    out += bikes
    for i, w in enumerate(loose):
        x1, y1, x2, y2 = w.xyxy
        # The rider's head and shoulders are about the top third of a bike-plus-rider box.
        out.append(Box(w.cls, (x1, y1 + 0.35 * (y2 - y1) if i in ridden else y1, x2, y2), w.score))

    for cls in ("animal", "traffic_light", "traffic_sign"):
        kept = [b for b in human if b.cls == cls]
        if cls not in labelled:
            for b in best_first(b for b in general if b.cls == cls):
                if not any(same(b.xyxy, k.xyxy) for k in kept):
                    kept.append(b)
        out += kept
    return out


def own_bonnet(box, width, height):
    """A dashcam often sees the front of its own car, which must not become a car ahead."""
    x1, y1, x2, y2 = box.xyxy
    return box.cls in FOUR_WHEEL and x2 - x1 > 0.5 * width and y1 > 0.7 * height


def clean(boxes, width, height):
    """Clip to the photo and drop what is only a few pixels wide for the phone model."""
    scale, kept = INPUT / max(width, height), []
    for b in boxes:
        x1, y1, x2, y2 = (min(max(v, 0), m) for v, m in zip(b.xyxy, (width, height, width, height)))
        w, h = (x2 - x1) * scale, (y2 - y1) * scale
        if min(w, h) >= 2 and max(w, h) >= 5:
            kept.append(b._replace(xyxy=(x1, y1, x2, y2)))
    return kept


# ---------------------------------------------------------------- downloading

def fetch(url, tries=4):
    for attempt in range(tries):
        try:
            with urllib.request.urlopen(url, timeout=60) as reply:
                return reply.read()
        except urllib.error.HTTPError as error:
            if error.code in (403, 404, 410) or attempt == tries - 1:
                raise
        except OSError:
            if attempt == tries - 1:
                raise
        time.sleep(2 ** attempt)


def download(url, path, sha256=None):
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        partial = path.with_suffix(".part")
        with urllib.request.urlopen(url, timeout=60) as reply, open(partial, "wb") as f:
            while chunk := reply.read(1 << 20):
                f.write(chunk)
        partial.rename(path)
    if sha256:
        digest = hashlib.sha256()
        with open(path, "rb") as f:
            while chunk := f.read(1 << 20):
                digest.update(chunk)
        if digest.hexdigest() != sha256:
            raise SystemExit(f"SHA-256 mismatch for {path}. Delete it and try again.")
    return path


def in_order(pool, function, jobs, ahead):
    """Run function over jobs in threads, a few ahead. A failed job is reported and skipped."""
    waiting, jobs, failed = deque(), iter(jobs), 0
    while True:
        for job in jobs:
            waiting.append(pool.submit(function, job))
            if len(waiting) >= ahead:
                break
        if not waiting:
            break
        try:
            result = waiting.popleft().result()
        except Exception as error:
            failed += 1
            if failed <= 3:
                print(f"  skipped one download: {type(error).__name__}: {error}", flush=True)
        else:
            yield result
    if failed:
        print(f"  {failed} downloads failed in total", flush=True)


# ---------------------------------------------------------------- the four sources

def dashcam(pool, train, valid, cache, rng):
    """Every 10th frame of shards spread over the whole set. Whole shards go to train or valid."""
    per_shard, every = 100, 10
    for_valid = -(-valid // per_shard)
    count = -(-train // per_shard) + for_valid
    shards = [round(i * (DASHCAM_SHARDS - 1) / max(count - 1, 1)) for i in range(count)]
    held_out = set(shards[1::max(count // max(for_valid, 1), 1)][:for_valid])
    credit = ("ThirdEye Labs, Indian Road Driving Dataset", "CC BY 4.0",
              f"{HF}/datasets/thirdeyelabs/indian-road-dataset")

    def read(shard):
        url = f"{DASHCAM}/data/train-{shard:05d}-of-{DASHCAM_SHARDS:05d}.tar"
        for attempt in range(3):
            photos, seen = [], 0
            try:
                with urllib.request.urlopen(url, timeout=120) as reply, tarfile.open(fileobj=reply, mode="r|") as tar:
                    for member in tar:
                        if member.name.endswith(".jpg"):
                            if seen % every == 0:
                                photos.append(Photo("dashcam", "valid" if shard in held_out else "train",
                                                    "dash_" + Path(member.name).name, tar.extractfile(member).read(),
                                                    [], frozenset(), credit))
                            seen += 1
                return photos
            except (OSError, tarfile.TarError):
                if attempt == 2:
                    raise
                time.sleep(5)

    left = {"train": train, "valid": valid}
    for photos in in_order(pool, read, shards, ahead=6):
        for photo in photos:
            if left[photo.split] > 0:
                left[photo.split] -= 1
                yield photo


def uvh(pool, train, valid, cache, rng):
    listing = json.loads(fetch(f"{HF}/api/datasets/iisc-aim/UVH-26/revision/{UVH_REVISION}"))
    paths = {f["rfilename"].rsplit("/", 1)[-1]: f["rfilename"]
             for f in listing["siblings"] if f["rfilename"].endswith(".png")}
    labelled = frozenset(UVH_CLASSES.values())
    credit = ("AIM @ IISc, UVH-26 (Sharma et al., 2025)", "CC BY 4.0", f"{HF}/datasets/iisc-aim/UVH-26")
    jobs = []
    for split, folder, wanted in (("train", "Train", train), ("valid", "Val", valid)):
        index = json.loads(download(f"{UVH}/UVH-26-{folder}/UVH-26-MV-{folder}.json",
                                    cache / f"uvh_{split}.json").read_text())
        names, boxes = {c["id"]: c["name"] for c in index["categories"]}, defaultdict(list)
        for a in index["annotations"]:
            x, y, w, h = a["bbox"]
            name = names[a["category_id"]]
            boxes[a["image_id"]].append(
                Box(UVH_CLASSES[name], (x, y, x + w, y + h), 1.0, name in ("Two-wheeler", "Bicycle")))
        images = [i for i in index["images"] if boxes[i["id"]]]
        rng.shuffle(images)
        # The rarest classes first, for up to a third of the photos; the rest at random.
        chosen = [i for i in images if any(b.cls in ("bicycle", "vehicle_fallback") for b in boxes[i["id"]])][:wanted // 3]
        rare = {i["id"] for i in chosen}
        chosen += [i for i in images if i["id"] not in rare][:wanted - len(chosen)]
        jobs += [(split, i["file_name"], boxes[i["id"]]) for i in chosen]

    def read(job):
        split, name, boxes = job
        return Photo("uvh", split, f"uvh_{name[:-4]}.jpg", fetch(f"{UVH}/{paths[name]}"), boxes, labelled, credit)

    yield from in_order(pool, read, jobs, ahead=48)


def coco(pool, train, valid, cache, rng):
    archive = zipfile.ZipFile(download(f"{COCO}/annotations/annotations_trainval2017.zip", cache / "coco.zip"))
    labelled = frozenset(COCO_CLASSES.values())
    road = {"bicycle", "car", "motorcycle", "bus", "truck", "traffic light", "stop sign",
            "cow", "sheep", "horse", "elephant"}
    jobs = []
    for split, folder, wanted in (("train", "train2017", train), ("valid", "val2017", valid)):
        index = json.loads(archive.read(f"annotations/instances_{folder}.json"))
        names, boxes, seen = {c["id"]: c["name"] for c in index["categories"]}, defaultdict(list), defaultdict(set)
        for a in index["annotations"]:
            name = names[a["category_id"]]
            seen[a["image_id"]].add(name)
            if name in COCO_CLASSES and not a["iscrowd"]:
                x, y, w, h = a["bbox"]
                boxes[a["image_id"]].append(Box(COCO_CLASSES[name], (x, y, x + w, y + h)))
        licences = {entry["id"]: entry["name"] for entry in index["licenses"]}
        images = [i for i in index["images"] if i["license"] in COCO_LICENCES and seen[i["id"]] & road]
        rng.shuffle(images)
        jobs += [(split, i["file_name"], f"{COCO}/{folder}/{i['file_name']}", boxes[i["id"]],
                  ("Flickr photographer, see link", licences[i["license"]], i["flickr_url"])) for i in images[:wanted]]

    def read(job):
        split, name, url, boxes, credit = job
        return Photo("coco", split, f"coco_{name}", fetch(url), boxes, labelled, credit)

    yield from in_order(pool, read, jobs, ahead=64)


def open_images(pool, train, valid, cache, rng):
    jobs = []
    for split, folder, wanted, boxes_url, photos_url in (
            ("train", "train", train, "v6/oidv6-train-annotations-bbox.csv",
             "2018_04/train/train-images-boxable-with-rotation.csv"),
            ("valid", "validation", valid, "v5/validation-annotations-bbox.csv",
             "2018_04/validation/validation-images-with-rotation.csv")):
        if not wanted:
            continue
        rows, kinds, drawings = defaultdict(list), defaultdict(set), set()
        with urllib.request.urlopen(f"{OPEN_IMAGES}/{boxes_url}", timeout=120) as reply:
            for line in io.TextIOWrapper(reply, encoding="utf-8"):
                image, _, label, _, x1, x2, y1, y2, _, _, group, depiction = line.split(",", 12)[:12]
                if label not in OPEN_IMAGES_CLASSES:
                    continue
                kinds[image].add(label)
                if depiction == "1":
                    drawings.add(image)
                elif group != "1":  # one box round a whole crowd; the models mark its members instead
                    rows[image].append((OPEN_IMAGES_CLASSES[label], float(x1), float(y1), float(x2), float(y2)))
        usable = sorted(i for i in kinds if i not in drawings and rows[i])
        road = [i for i in usable if kinds[i] & OPEN_IMAGES_ROAD]
        cattle = [i for i in usable if kinds[i] & OPEN_IMAGES_CATTLE and not kinds[i] & OPEN_IMAGES_ROAD]
        rng.shuffle(road)
        rng.shuffle(cattle)
        chosen = road[:wanted * 2 // 3]
        chosen += cattle[:wanted - len(chosen)]
        credits, ids = {}, set(chosen)
        with urllib.request.urlopen(f"{OPEN_IMAGES}/{photos_url}", timeout=120) as reply:
            for row in csv.DictReader(io.TextIOWrapper(reply, encoding="utf-8", newline="")):
                if row["ImageID"] in ids:
                    credits[row["ImageID"]] = (row["Author"], row["License"], row["OriginalLandingURL"])
        jobs += [(split, i, f"{OPEN_IMAGES_PHOTOS}/{folder}/{i}.jpg", rows[i], credits[i]) for i in chosen if i in credits]

    def read(job):
        from PIL import Image
        split, image, url, rows, credit = job
        data = fetch(url)
        w, h = Image.open(io.BytesIO(data)).size
        boxes = [Box(cls, (x1 * w, y1 * h, x2 * w, y2 * h)) for cls, x1, y1, x2, y2 in rows]
        return Photo("openimages", split, f"oi_{image}.jpg", data, boxes, frozenset({"traffic_sign"}), credit)

    yield from in_order(pool, read, jobs, ahead=64)


SOURCES = {"dashcam": dashcam, "uvh": uvh, "coco": coco, "openimages": open_images}


# ---------------------------------------------------------------- the two labelling models

class Labeller:
    def __init__(self, cache):
        import torch
        from libreyolo import LibreYOLO

        self.torch = torch
        general = download(GENERAL_MODEL[0], cache / "LibreYOLO9c.pt", GENERAL_MODEL[1])
        original = download(VEHICLE_MODEL[0], cache / "uvh_original.pth", VEHICLE_MODEL[1])
        vehicle = cache / "UVH-rtdetrv2x.pth"
        if not vehicle.exists():  # drop the optimiser state, which is most of the file
            state = torch.load(original, map_location="cpu", weights_only=True)["ema"]["module"]
            torch.save({"ema": {"module": state}}, vehicle)
        self.general, self.vehicle = LibreYOLO(str(general)), LibreYOLO(str(vehicle))
        self.vehicle_names = dict(enumerate(UVH_CLASSES, start=1))  # the weights file does not name them

    def __call__(self, images, source):
        """The two models' boxes for photos of one source."""
        imgsz = 1280 if source == "uvh" else 960  # people are far away in UVH-26
        with self.torch.autocast("cuda", enabled=self.torch.cuda.is_available()):
            general = self.general.predict(images, imgsz=imgsz, conf=0.35, batch=len(images))
            # Only where the photos look like its training data: it calls close-ups of cows and signs buses.
            vehicles = (self.vehicle.predict(images, imgsz=640, conf=0.4, batch=len(images))
                        if source == "dashcam" else [None] * len(images))
        return [(self._boxes(v, self._vehicle) if v else [], self._boxes(g, self._general))
                for v, g in zip(vehicles, general)]

    @staticmethod
    def _boxes(result, convert):
        found = result.boxes
        rows = zip(found.xyxy.tolist(), found.cls.tolist(), found.conf.tolist())
        return [box for xyxy, cls, score in rows if (box := convert(int(cls), tuple(xyxy), score))]

    def _vehicle(self, cls, xyxy, score):
        name = self.vehicle_names.get(cls, "Others")
        if name == "Others" or (score < 0.5 and name != "Three-wheeler"):
            return None
        return Box(UVH_CLASSES[name], xyxy, score, name in ("Two-wheeler", "Bicycle"))

    def _general(self, cls, xyxy, score):
        name = COCO_CLASSES.get(self.general.names[cls])
        return Box(name, xyxy, score) if name and (score >= 0.45 or name not in FOUR_WHEEL) else None


# ---------------------------------------------------------------- putting it together

def save(path, image):
    image = image.copy()
    image.thumbnail((MAX_SIDE, MAX_SIDE))
    image.save(path, quality=90)
    return image.size


def build(out, wanted, batch=8, seed=0, cache=None):
    from PIL import Image

    out = Path(out)
    cache = Path(cache or out.with_name(out.name + "_cache"))
    for split in ("train", "valid"):
        (out / split).mkdir(parents=True, exist_ok=True)
    label, rng = Labeller(cache), random.Random(seed)
    categories = [{"id": i + 1, "name": name, "supercategory": "road"} for i, name in enumerate(CLASSES)]
    index = {split: {"images": [], "annotations": [], "categories": categories} for split in ("train", "valid")}
    credits, counts = [], defaultdict(Counter)

    def add(photos, savers):
        images = [Image.open(io.BytesIO(p.data)).convert("RGB") for p in photos]
        saved = [savers.submit(save, out / p.split / p.name, image) for p, image in zip(photos, images)]
        found = label(images, photos[0].source)
        for photo, image, (vehicles, general), size in zip(photos, images, found, saved):
            (w, h), split, count = size.result(), index[photo.split], counts[f"{photo.split}/{photo.source}"]
            sx, sy, image_id = w / image.width, h / image.height, len(split["images"]) + 1
            split["images"].append({"id": image_id, "file_name": photo.name, "width": w, "height": h})
            if photo.source == "dashcam":
                vehicles, general = ([b for b in found if not own_bonnet(b, *image.size)] for found in (vehicles, general))
            for b in clean(merge(photo.boxes, photo.labelled, vehicles, general), *image.size):
                x1, y1, x2, y2 = b.xyxy[0] * sx, b.xyxy[1] * sy, b.xyxy[2] * sx, b.xyxy[3] * sy
                split["annotations"].append({
                    "id": len(split["annotations"]) + 1, "image_id": image_id, "iscrowd": 0,
                    "category_id": CLASSES.index(b.cls) + 1, "area": round((x2 - x1) * (y2 - y1), 2),
                    "bbox": [round(v, 2) for v in (x1, y1, x2 - x1, y2 - y1)]})
                count[b.cls] += 1
            count["images"] += 1
            credits.append((f"{photo.split}/{photo.name}", photo.source, *photo.credit))

    with ThreadPoolExecutor(24) as pool, ThreadPoolExecutor(4) as savers:
        for source, (train, valid) in wanted.items():
            if not train and not valid:
                continue
            print(f"{source}: up to {train} training and {valid} validation photos", flush=True)
            started, done, group = time.time(), 0, []
            for photo in SOURCES[source](pool, train, valid, cache, rng):
                group.append(photo)
                if len(group) == batch:
                    add(group, savers)
                    done, group = done + batch, []
                    if done % (batch * 60) == 0:
                        print(f"  {done} done, {done / (time.time() - started):.1f} a second", flush=True)
            if group:
                add(group, savers)

    with open(out / "ATTRIBUTION.csv", "w", newline="", encoding="utf-8") as f:
        csv.writer(f).writerows([("image", "source", "author", "licence", "link"), *credits])
    (out / "sources.json").write_text(json.dumps({
        "sources": __doc__.split("Sources, ", 1)[1].splitlines(), "pinned": {"dashcam": DASHCAM, "uvh": UVH},
        "label_models": [VEHICLE_MODEL, GENERAL_MODEL], "seed": seed,
        "counts": {name: dict(found) for name, found in counts.items()}}, indent=2))
    for split, content in index.items():  # last, so that they mark a finished dataset
        (out / split / "_annotations.coco.json").write_text(json.dumps(content))
    for name, found in sorted(counts.items()):
        print(f"{name}: " + ", ".join(f"{k} {found[k]}" for k in ("images", *CLASSES) if found[k]))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--out", required=True)
    parser.add_argument("--cache", help="downloads that can be reused; default is <out>_cache")
    parser.add_argument("--batch", type=int, default=8)
    defaults = {"dashcam": (12000, 800), "uvh": (5000, 600), "coco": (6000, 300), "openimages": (4500, 300)}
    for name, value in defaults.items():
        parser.add_argument(f"--{name}", type=int, nargs=2, metavar=("TRAIN", "VALID"), default=value)
    args = parser.parse_args()
    if (Path(args.out) / "valid/_annotations.coco.json").exists():
        raise SystemExit(f"{args.out} already holds a finished dataset.")
    build(args.out, {name: getattr(args, name) for name in defaults}, args.batch, cache=args.cache)


if __name__ == "__main__":
    main()
