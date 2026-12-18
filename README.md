# hw-aff3ct

Décodeurs de canal matériels, vérifiés au bit près contre AFF3CT.

Le travail sur les codes polaires est dans [`Polar_SC/`](Polar_SC/README.md) : générateur Chisel de décodeurs SC et SC à
liste (entièrement déroulés, semi-déroulés, repliés), modèle C++ exact de chaque circuit branché sur AFF3CT, scripts de
simulation et de placement-routage.

Pour refaire le décodeur SC du code polaire raccourci (400,320) sur VU13P : compiler le banc (section « Banc » de
`Polar_SC/README.md`), puis lancer `Polar_SC/scripts/repro_400_320.sh`. Conditions et résultats : section
« Code raccourci (400,320) et (512,410) sur VU13P » du même README.

Le dossier `Polar_SC/` est sous licence MIT (`Polar_SC/LICENSE`). Les autres dossiers (`Incrementer`, `Viterbi`, `SV`,
`Common`) viennent du dépôt d'origine, [madellimac/hw-aff3ct](https://github.com/madellimac/hw-aff3ct), et ne sont pas couverts par cette licence.
