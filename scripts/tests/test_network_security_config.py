import hashlib
from pathlib import Path
import ssl
import unittest
from xml.etree import ElementTree


APP = Path(__file__).resolve().parents[2] / "app/src/main"
ANDROID = "{http://schemas.android.com/apk/res/android}"
CAS = {
    "harica_tls_rsa_root_ca_2021": "d95d0e8eda79525bf9beb11b14d2100d3294985f0c62d9fabd9cd999eccb7b1d",
    "harica_tls_ecc_root_ca_2021": "3f99cc474acfce4dfed58794665e478d1547739f2e780f1bb4ca9b133097d401",
}


class NetworkSecurityConfigTest(unittest.TestCase):
    def test_supplemental_ca_is_limited_to_ecmwf(self):
        manifest = ElementTree.parse(APP / "AndroidManifest.xml").getroot()
        application = manifest.find("application")
        self.assertIsNotNone(application)
        self.assertEqual(application.get(ANDROID + "networkSecurityConfig"), "@xml/network_security_config")
        self.assertEqual(application.get(ANDROID + "usesCleartextTraffic"), "false")

        config = ElementTree.parse(APP / "res/xml/network_security_config.xml").getroot()
        self.assertEqual([element.tag for element in config], ["base-config", "domain-config"])
        base, ecmwf = config
        self.assertEqual(base.get("cleartextTrafficPermitted"), "false")
        self.assertEqual([certificate.get("src") for certificate in base.findall("trust-anchors/certificates")],
                         ["system"])
        self.assertEqual(len(ecmwf.findall("domain")), 1)
        domain = ecmwf.find("domain")
        self.assertEqual(domain.text, "data.ecmwf.int")
        self.assertEqual(domain.get("includeSubdomains"), "false")
        self.assertNotEqual(ecmwf.get("cleartextTrafficPermitted"), "true")
        self.assertEqual(ecmwf.find("certificateTransparency").get("enabled"), "true")
        self.assertEqual(
            [certificate.get("src") for certificate in ecmwf.findall("trust-anchors/certificates")],
            ["system", *(f"@raw/{name}" for name in CAS)],
        )

    def test_bundled_cas_match_harica_public_roots(self):
        for name, expected in CAS.items():
            with self.subTest(root=name):
                pem = (APP / f"res/raw/{name}.pem").read_text(encoding="ascii")
                self.assertEqual(pem.count("-----BEGIN CERTIFICATE-----"), 1)
                self.assertEqual(pem.count("-----END CERTIFICATE-----"), 1)
                digest = hashlib.sha256(ssl.PEM_cert_to_DER_cert(pem)).hexdigest()
                self.assertEqual(digest, expected)
