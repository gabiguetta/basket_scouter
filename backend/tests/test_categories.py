from sales_finder.categories import LONG_LASTING, category


def test_categories_from_names():
    assert category("חלב בקרטון 3% שומן 1 ל' פיקוח") == "dairy"      # not meat ("בקר" inside "בקרטון")
    assert category("בשר בקר טחון") == "meat"
    assert category("חיתולי פמפרס פרימיום") == "baby"
    assert category("פיניש קפסולות אולטימ") == "cleaning"
    assert category("ציפס קלאסי קפוא 15 קג") == "frozen"
    assert category("משהו לא מוכר", is_weighted=True) == "produce"
    assert category(None) == "other"


def test_long_lasting_excludes_fresh_food():
    assert {"baby", "cleaning", "pantry"} <= LONG_LASTING
    assert not {"dairy", "bread", "produce", "meat"} & LONG_LASTING


def test_categories_avoid_known_mixups():
    assert category("קפסולות ארומה קפוצינ") == "drinks"                # coffee, not dishwasher capsules
    assert category("קראנץ' רולס קרם עוגי") == "pantry"                # cereal, not hygiene ("קרם")
    assert category("אוראו עוגיות ממולאות קרם וניל") == "snacks"
    assert category("חטיפי פיצה בתוספת זיתים, מוקפא") == "frozen"
    assert category("שבולת שועל דקה 400 גרם") == "pantry"
    assert category("קרם גוף") == "hygiene"


def test_sauces_cookies_and_capsules_are_not_drinks_hygiene_or_cleaning():
    from sales_finder.categories import category
    assert category("הלמנס רוטב בורגר 420") == "pantry" and category("קרם ברולה") == "pantry"
    assert category("היט מיניס במילוי קרם") == "snacks" and category("פיטנס פריכיות דקות") == "snacks"
    assert category("קפסולות Starbuck קרמל") == "drinks" and category("נס קפה") == "drinks"
